package com.kesho.linksync.core.model

import com.kesho.linksync.core.db.TrustedDevice
import com.kesho.linksync.features.connectivity.ConnectionStatus

/**
 * Internal data class used by the auto-reconnect observer to combine
 * multiple StateFlows into a single emission for evaluation.
 */
data class DataBundle(
    val status: ConnectionStatus,
    val medium: String?,
    val trusted: List<TrustedDevice>,
    val discovered: List<DeviceInfo>
)
