package com.kesho.linksync.core.model

/**
 * Represents a discovered LinkSync device on the network.
 *
 * This is the shared data class consumed by both discovery services
 * (mDNS and BLE), the ViewModel, and the Compose UI. It acts as the
 * common "currency" that bridges Ashwin's discovery layer and Keshore's
 * protocol layer.
 *
 * When Ashwin's mDNS scanner finds a device, it populates [ipAddress].
 * When his BLE scanner finds a device, [ipAddress] will be null until
 * a Wi-Fi connection can resolve the address.
 *
 * @property id The unique device identifier (device_uuid_hex from TXT records).
 * @property name User-friendly display name from the TXT record.
 * @property ipAddress The resolved IP address. Non-null for mDNS, null for BLE-only.
 * @property port The port the LinkSync listener is bound to (default 12716).
 * @property os The operating system of the discovered device ("windows" or "android").
 * @property version The protocol version advertised by the device.
 * @property certFingerprint SHA256 certificate fingerprint for TOFU verification.
 * @property source How this device was discovered (mDNS or BLE).
 */
data class DeviceInfo(
    val id: String,
    val name: String,
    val ipAddress: String? = null,
    val macAddress: String? = null,
    val port: Int = 12716,
    val os: String = "unknown",
    val version: String = "1.0",
    val certFingerprint: String? = null,
    val source: DiscoverySource,
)
