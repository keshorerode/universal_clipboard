use anyhow::{Context, Result};
use chrono::{DateTime, Utc};
use serde::{Deserialize, Serialize};
use sqlx::{sqlite::SqliteConnectOptions, Pool, Sqlite, SqlitePool};
use std::path::PathBuf;

#[derive(Debug, Serialize, Deserialize, sqlx::FromRow)]
pub struct TrustedDevice {
    pub device_id: String,
    pub device_name: String,
    pub public_key: String,
    pub x_public_key: String, // Added for session resumption
    pub tls_fingerprint: Option<String>,
    pub last_seen: DateTime<Utc>,
    pub connection_type: String,
}

#[derive(Debug, Serialize, Deserialize, Clone, sqlx::FromRow)]

pub struct ClipboardEntry {
    pub id: Option<i64>,
    pub content: String,
    pub mime_type: String,
    pub hash: String,
    pub source_device: String,
    pub timestamp: DateTime<Utc>,
}

pub struct DbManager {
    pool: Pool<Sqlite>,
}

impl DbManager {
    pub async fn init(storage_path: PathBuf) -> Result<Self> {
        let db_path = storage_path.join("linksync.db");
        let options = SqliteConnectOptions::new()
            .filename(db_path)
            .create_if_missing(true);

        let pool = SqlitePool::connect_with(options)
            .await
            .context("Failed to connect to SQLite database")?;

        let manager = Self { pool };
        manager.migrate().await?;

        Ok(manager)
    }

    async fn migrate(&self) -> Result<()> {
        sqlx::query(
            "CREATE TABLE IF NOT EXISTS trusted_devices (
                device_id TEXT PRIMARY KEY,
                device_name TEXT NOT NULL,
                public_key TEXT NOT NULL,
                x_public_key TEXT NOT NULL,
                tls_fingerprint TEXT,
                last_seen DATETIME NOT NULL,
                connection_type TEXT NOT NULL
            )",
        )
        .execute(&self.pool)
        .await
        .context("Failed to create trusted_devices table")?;

        sqlx::query(
            "CREATE TABLE IF NOT EXISTS settings (
                key TEXT PRIMARY KEY,
                value TEXT NOT NULL
            )",
        )
        .execute(&self.pool)
        .await
        .context("Failed to create settings table")?;

        sqlx::query(
            "CREATE TABLE IF NOT EXISTS clipboard_history (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                content TEXT NOT NULL,
                mime_type TEXT NOT NULL,
                hash TEXT NOT NULL UNIQUE,
                source_device TEXT NOT NULL,
                timestamp DATETIME NOT NULL
            )"
        )
        .execute(&self.pool)
        .await
        .context("Failed to create clipboard_history table")?;

        Ok(())
    }

    pub async fn add_trusted_device(&self, device: TrustedDevice) -> Result<()> {
        sqlx::query(
            "INSERT OR REPLACE INTO trusted_devices 
            (device_id, device_name, public_key, x_public_key, tls_fingerprint, last_seen, connection_type)
            VALUES (?, ?, ?, ?, ?, ?, ?)"
        )
        .bind(device.device_id)
        .bind(device.device_name)
        .bind(device.public_key)
        .bind(device.x_public_key)
        .bind(device.tls_fingerprint)
        .bind(device.last_seen)
        .bind(device.connection_type)
        .execute(&self.pool)
        .await
        .context("Failed to insert trusted device")?;

        Ok(())
    }

    pub async fn get_trusted_device(&self, device_id: &str) -> Result<Option<TrustedDevice>> {
        sqlx::query_as::<_, TrustedDevice>("SELECT * FROM trusted_devices WHERE device_id = ?")
            .bind(device_id)
            .fetch_optional(&self.pool)
            .await
            .context("Failed to fetch trusted device")
    }

    pub async fn list_trusted_devices(&self) -> Result<Vec<TrustedDevice>> {
        sqlx::query_as::<_, TrustedDevice>("SELECT * FROM trusted_devices")
            .fetch_all(&self.pool)
            .await
            .context("Failed to list trusted devices")
    }

    pub async fn remove_trusted_device(&self, device_id: &str) -> Result<()> {
        sqlx::query("DELETE FROM trusted_devices WHERE device_id = ?")
            .bind(device_id)
            .execute(&self.pool)
            .await
            .context("Failed to delete trusted device")?;
        Ok(())
    }

    // ── Settings CRUD ────────────────────────────────────────────

    pub async fn get_setting(&self, key: &str) -> Result<Option<String>> {
        let row: Option<(String,)> = sqlx::query_as("SELECT value FROM settings WHERE key = ?")
            .bind(key)
            .fetch_optional(&self.pool)
            .await
            .context("Failed to fetch setting")?;

        Ok(row.map(|r| r.0))
    }

    pub async fn put_setting(&self, key: &str, value: &str) -> Result<()> {
        sqlx::query("INSERT OR REPLACE INTO settings (key, value) VALUES (?, ?)")
            .bind(key)
            .bind(value)
            .execute(&self.pool)
            .await
            .context("Failed to upsert setting")?;
        Ok(())
    }

    pub async fn remove_setting(&self, key: &str) -> Result<()> {
        sqlx::query("DELETE FROM settings WHERE key = ?")
            .bind(key)
            .execute(&self.pool)
            .await
            .context("Failed to delete setting")?;
        Ok(())
    }

    // ── Clipboard History ────────────────────────────────────────

    pub async fn add_clipboard_entry(&self, entry: ClipboardEntry) -> Result<()> {
        sqlx::query(
            "INSERT OR IGNORE INTO clipboard_history 
            (content, mime_type, hash, source_device, timestamp)
            VALUES (?, ?, ?, ?, ?)"
        )
        .bind(entry.content)
        .bind(entry.mime_type)
        .bind(entry.hash)
        .bind(entry.source_device)
        .bind(entry.timestamp)
        .execute(&self.pool)
        .await
        .context("Failed to insert clipboard entry")?;

        Ok(())
    }

    pub async fn list_clipboard_history(&self, limit: i64) -> Result<Vec<ClipboardEntry>> {
        sqlx::query_as::<_, ClipboardEntry>(
            "SELECT * FROM clipboard_history ORDER BY timestamp DESC LIMIT ?"
        )
        .bind(limit)
        .fetch_all(&self.pool)
        .await
        .context("Failed to list clipboard history")
    }
}
