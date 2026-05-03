package com.kesho.linksync.core.model

/**
 * Indicates how a [DeviceInfo] was discovered.
 *
 * This enum allows the UI to display a visual badge (📡 Wi-Fi / 📶 BLE)
 * and lets the ViewModel decide which transport path to use when the
 * user taps "Connect".
 */
enum class DiscoverySource {
    /** Discovered via mDNS (NsdManager) over Wi-Fi LAN. Has an IP address. */
    MDNS,

    /** Discovered via BLE advertisement. No IP until Wi-Fi handoff. */
    BLE,
}
