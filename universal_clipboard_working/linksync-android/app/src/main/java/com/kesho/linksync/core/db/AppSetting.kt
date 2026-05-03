package com.kesho.linksync.core.db

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * Generic key-value settings table for storing app configuration.
 *
 * Examples:
 *   key = "theme"         → value = "dark"
 *   key = "auto_sync"     → value = "true"
 *   key = "sync_interval" → value = "30"
 */
@Entity(tableName = "settings")
data class AppSetting(
    @PrimaryKey val key: String,
    val value: String
)
