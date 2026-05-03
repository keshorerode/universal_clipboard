use anyhow::{Context, Result};
use chrono::{Duration, Utc};
use ed25519_dalek::SigningKey;
use rand::rngs::OsRng;
use rand::RngCore;
use serde::{Deserialize, Serialize};
use std::fs;
use std::path::PathBuf;
use std::sync::Mutex;
use subtle::ConstantTimeEq;
use uuid::Uuid;
use x25519_dalek::{PublicKey, StaticSecret};

#[derive(Serialize, Deserialize, Clone)]
pub struct PairingToken {
    pub token: String,
    pub expires_at: i64,
}

#[derive(Serialize, Deserialize)]
pub struct DeviceIdentity {
    pub device_id: String,
    pub device_name: String,
    pub ed25519_seed: [u8; 32],
    pub x25519_secret: [u8; 32],
}

impl Drop for DeviceIdentity {
    fn drop(&mut self) {
        // Zeroize seeds and secrets on drop
        self.ed25519_seed.iter_mut().for_each(|b| *b = 0);
        self.x25519_secret.iter_mut().for_each(|b| *b = 0);
    }
}

#[derive(Serialize, Deserialize)]
pub struct QrPayload {
    pub device_id: String,
    pub device_name: String,
    pub public_key: String,
    pub tls_fingerprint: String,
    pub pairing_token: String,
    pub expires_at: i64,
    pub ip: String,
    pub port: u16,
    pub bluetooth_mac: Option<String>,
}

pub struct IdentityManager {
    identity: DeviceIdentity,
    current_token: Mutex<Option<PairingToken>>,
}

impl IdentityManager {
    pub fn load_or_create(storage_path: PathBuf) -> Result<Self> {
        let identity_file = storage_path.join("identity.json");

        let identity = if identity_file.exists() {
            let data =
                fs::read_to_string(&identity_file).context("Failed to read identity file")?;
            serde_json::from_str(&data).context("Failed to parse identity file")?
        } else {
            // Create directories if they don't exist
            if let Some(parent) = identity_file.parent() {
                fs::create_dir_all(parent).context("Failed to create identity directory")?;
            }

            let mut seed = [0u8; 32];
            OsRng.fill_bytes(&mut seed);

            let mut x_secret = [0u8; 32];
            OsRng.fill_bytes(&mut x_secret);

            let device_name = whoami::devicename();
            let identity = DeviceIdentity {
                device_id: Uuid::new_v4().to_string(),
                device_name,
                ed25519_seed: seed,
                x25519_secret: x_secret,
            };

            let data =
                serde_json::to_string_pretty(&identity).context("Failed to serialize identity")?;

            // BUG-H3 WARNING: Private keys are stored in plaintext JSON.
            // TODO: On Windows, use DPAPI (Data Protection API) to encrypt the file contents.
            // For now, ensure the file has restricted permissions.
            fs::write(&identity_file, data).context("Failed to write identity file")?;

            // 🔒 Task E.2: Secure file permissions (Owner Only)
            // TODO: Use a crate like 'windows-acl' or 'winapi' to implement proper ACL handling
            // for the identity file. Standard library 'set_readonly' does not restrict access.

            identity
        };

        Ok(Self {
            identity,
            current_token: Mutex::new(None),
        })
    }

    pub fn get_device_id(&self) -> &str {
        &self.identity.device_id
    }

    pub fn get_device_name(&self) -> &str {
        &self.identity.device_name
    }

    pub fn get_public_key(&self) -> String {
        let signing_key = SigningKey::from_bytes(&self.identity.ed25519_seed);
        hex::encode(signing_key.verifying_key().to_bytes())
    }

    pub fn get_x_public_key(&self) -> [u8; 32] {
        let secret = StaticSecret::from(self.identity.x25519_secret);
        PublicKey::from(&secret).to_bytes()
    }

    pub fn derive_shared_secret(&self, peer_public_hex: &str) -> Result<[u8; 32]> {
        let peer_public_bytes =
            hex::decode(peer_public_hex).context("Failed to decode peer public key hex")?;

        // 🔒 Task E.3: Length validation
        if peer_public_bytes.len() != 32 {
            anyhow::bail!(
                "Invalid peer public key length: expected 32 bytes, got {}",
                peer_public_bytes.len()
            );
        }

        let mut peer_bytes = [0u8; 32];
        peer_bytes.copy_from_slice(&peer_public_bytes);

        let peer_public = PublicKey::from(peer_bytes);
        let my_secret = StaticSecret::from(self.identity.x25519_secret);

        let shared_secret = my_secret.diffie_hellman(&peer_public);
        Ok(shared_secret.to_bytes())
    }

    pub fn generate_pairing_qr(&self) -> Result<String> {
        let now = Utc::now();
        let mut current_token = self.current_token.lock().unwrap();

        // Check if current token is still valid (at least 30s remaining)
        if let Some(token) = &*current_token {
            if token.expires_at > now.timestamp() + 30 {
                return self.serialize_qr_payload(token);
            }
        }

        // Generate new token
        let token = Uuid::new_v4().to_string();
        let expires_at = now + Duration::minutes(5);
        let new_token = PairingToken {
            token,
            expires_at: expires_at.timestamp(),
        };

        *current_token = Some(new_token.clone());
        self.serialize_qr_payload(&new_token)
    }

    fn serialize_qr_payload(&self, token: &PairingToken) -> Result<String> {
        let local_ip = crate::utils::get_local_ip().unwrap_or_else(|| "0.0.0.0".to_string());
        let payload = QrPayload {
            device_id: self.identity.device_id.clone(),
            device_name: self.identity.device_name.clone(),
            public_key: self.get_public_key(),
            // BUG-M2 TODO: Generate real TLS certificate fingerprint for TOFU pinning.
            // In Phase 2, the TCP listener should use TLS 1.3 and this should be the
            // SHA-256 hash of the server's self-signed certificate.
            tls_fingerprint: "PENDING_TLS_IMPLEMENTATION".to_string(),
            pairing_token: token.token.clone(),
            expires_at: token.expires_at,
            ip: local_ip,
            port: 12716,
            bluetooth_mac: crate::network_bt::get_cached_bt_mac(),
        };

        serde_json::to_string(&payload).context("Failed to serialize QR payload")
    }

    pub fn validate_pairing_token(&self, token_str: &str) -> bool {
        let current_token = self.current_token.lock().unwrap();
        if let Some(token) = &*current_token {
            let now = Utc::now().timestamp();
            // 🔒 Task E.1: Constant-time comparison
            let tokens_match = token
                .token
                .as_bytes()
                .ct_eq(token_str.as_bytes())
                .unwrap_u8()
                == 1;
            tokens_match && token.expires_at > now
        } else {
            false
        }
    }

    pub fn invalidate_token(&self) {
        let mut current_token = self.current_token.lock().unwrap();
        *current_token = None;
    }
}
