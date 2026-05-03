package com.kesho.linksync.core.db

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Room Entity for storing local and remote clipboard history.
 *
 * @param id Auto-generated primary key.
 * @param content The actual clipboard text.
 * @param mimeType The type of content (usually "text/plain").
 * @param hash BLAKE3 hash of the content for deduplication.
 * @param sourceDevice The ID of the device that generated this clip (or "self").
 * @param timestamp Time of creation/sync.
 */
@Entity(
    tableName = "clipboard_history",
    indices = [Index(value = ["hash"], unique = true)]
)
data class ClipboardHistory(
    @PrimaryKey(autoGenerate = true) val id: Int = 0,
    val content: String,
    val mimeType: String,
    val hash: String,
    val sourceDevice: String,
    val timestamp: Long
)
