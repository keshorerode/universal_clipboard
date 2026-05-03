package com.kesho.linksync.core.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

/**
 * Data Access Object (DAO) for [ClipboardHistory].
 */
@Dao
interface ClipboardDao {
    @Query("SELECT * FROM clipboard_history ORDER BY timestamp DESC LIMIT 50")
    fun getClipboardHistory(): Flow<List<ClipboardHistory>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertClipboardHistory(entry: ClipboardHistory): Long

    @Query("SELECT * FROM clipboard_history WHERE hash = :hash LIMIT 1")
    suspend fun getEntryByHash(hash: String): ClipboardHistory?

    @Query("DELETE FROM clipboard_history")
    suspend fun clearHistory()
}
