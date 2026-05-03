package com.kesho.linksync.features.connectivity

import com.kesho.linksync.core.model.DeviceInfo
import com.kesho.linksync.core.db.TrustedDevice

/**
 * Represents the complete, immutable UI state for the Connectivity screen.
 *
 * This is the single source of truth that the ConnectivityScreen Composable
 * renders from. The ViewModel produces new instances of this state in response
 * to [ConnectivityIntent] actions, following the MVI architecture mandated
 * by the .agentrule.
 *
 * @property discoveredDevices Combined, deduplicated list from mDNS and BLE scanners.
 * @property isScanning Whether discovery is currently active.
 * @property connectionStatus Current status of the TCP socket connection.
 * @property error An optional error string to display via Snackbar.
 */
data class ConnectivityState(
    val discoveredDevices: List<DeviceInfo> = emptyList(),
    val isScanning: Boolean = false,
    val connectionStatus: ConnectionStatus = ConnectionStatus.DISCONNECTED,
    val errorEvent: ErrorEvent? = null,
    val isScannerOpen: Boolean = false,
    val isPairing: Boolean = false,
    val trustedDevices: List<TrustedDevice> = emptyList(),
    val activeMedium: String? = null,
    val clipboardHistory: List<com.kesho.linksync.core.db.ClipboardHistory> = emptyList(),
    val isAccessibilityEnabled: Boolean = false, // 📋 Task: Monitor sync permission
    val permissionsAllowed: Boolean = false // 🛡️ Onboarding: Track if all critical permissions are granted
)

/**
 * Enum representing the possible states of a TCP socket connection.
 */
enum class ConnectionStatus {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    ERROR,
}

/**
 * Wrapper for error events to ensure they trigger recomposition even if the string is identical.
 */
data class ErrorEvent(val message: String, val id: Long = System.currentTimeMillis())
