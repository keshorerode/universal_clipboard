package com.kesho.linksync.core.db

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "trusted_devices")
data class TrustedDevice(
    @PrimaryKey val deviceId: String,
    val deviceName: String,
    val publicKey: String,
    val xPublicKey: String,
    val tlsFingerprint: String?,
    val lastSeen: Long,
    val connectionType: String,
    val lastKnownIp: String? = null,
    val lastKnownPort: Int? = null,
    val macAddress: String? = null
)
