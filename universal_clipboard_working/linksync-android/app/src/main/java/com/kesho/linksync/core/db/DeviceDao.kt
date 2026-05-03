package com.kesho.linksync.core.db

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface DeviceDao {
    @Query("SELECT * FROM trusted_devices")
    fun getAllDevices(): Flow<List<TrustedDevice>>

    @Query("SELECT * FROM trusted_devices WHERE deviceId = :id LIMIT 1")
    suspend fun getDeviceById(id: String): TrustedDevice?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertDevice(device: TrustedDevice)

    @Delete
    suspend fun deleteDevice(device: TrustedDevice)

    @Query("DELETE FROM trusted_devices WHERE deviceId = :id")
    suspend fun deleteDeviceById(id: String)

    @Query("UPDATE trusted_devices SET lastKnownIp = :ip, lastKnownPort = :port, lastSeen = :lastSeen WHERE deviceId = :id")
    suspend fun updateLastKnownIp(id: String, ip: String, port: Int, lastSeen: Long = System.currentTimeMillis())
}
