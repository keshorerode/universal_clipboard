package com.kesho.linksync.features.connectivity

import com.kesho.linksync.core.model.DeviceInfo

/**
 * Sealed class representing all user-initiated actions on the Connectivity screen.
 *
 * Every UI interaction (button press, text change, tap) is funneled through
 * this typed Intent hierarchy. The ViewModel's `processIntent()` is the only
 * entry point, ensuring predictable, testable, and debuggable UI behavior
 * as required by the MVI architecture.
 */
sealed class ConnectivityIntent {

    /** Auto-starts discovery — mDNS first (priority), BLE as fallback. Runs in background. */
    data object StartDiscovery : ConnectivityIntent()

    /** Tears down both discovery services. */
    data object StopDiscovery : ConnectivityIntent()

    /** User taps a discovered device — initiates TCP connection to its IP. */
    data class ConnectToDevice(val device: DeviceInfo) : ConnectivityIntent()

    /** User scans a QR code — initiates secure pairing handshake. */
    data class PairDevice(val ip: String, val port: Int, val token: String, val mac: String? = null) : ConnectivityIntent() {
        override fun toString(): String {
            val maskedToken = if (token.length > 4) "***${token.takeLast(4)}" else "***"
            return "PairDevice(ip=$ip, port=$port, token=$maskedToken)"
        }
    }

    /** User dismisses an error message from the UI. */
    data object DismissError : ConnectivityIntent()

    /** Sets an explicit error message to be displayed to the user. */
    data class SetError(val message: String) : ConnectivityIntent()
}
