use anyhow::{Context, Result};
use serde::{Deserialize, Serialize};
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::Arc;
use tokio::io::BufReader;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::{TcpListener, TcpStream};
use tokio::sync::Semaphore;

use std::collections::{HashMap, HashSet};
use std::sync::Mutex;
use tauri::{AppHandle, Manager, Emitter};
use tauri_plugin_notification::NotificationExt;
use chrono::Utc;
use crate::auth::IdentityManager;
use crate::db::{DbManager, TrustedDevice, ClipboardEntry};
use crate::clipboard::ClipboardManager;

pub struct NetState {
    pub active_connections: AtomicUsize,
    pub secure_sessions: AtomicUsize,
    pub connected_devices: Mutex<HashSet<String>>,
    pub connection_mediums: Mutex<HashMap<String, String>>,
    pub session_senders: Mutex<HashMap<usize, tokio::sync::mpsc::Sender<Vec<u8>>>>,
    pub next_session_id: AtomicUsize,
}

impl NetState {
    pub fn new() -> Self {
        Self {
            active_connections: AtomicUsize::new(0),
            secure_sessions: AtomicUsize::new(0),
            connected_devices: Mutex::new(HashSet::new()),
            connection_mediums: Mutex::new(HashMap::new()),
            session_senders: Mutex::new(HashMap::new()),
            next_session_id: AtomicUsize::new(0),
        }
    }
}

#[derive(serde::Serialize, Clone)]
pub struct SessionStatus {
    pub active_connections: usize,
    pub secure_sessions: usize,
    pub connected_device_ids: Vec<String>,
    pub device_mediums: HashMap<String, String>,
}

pub fn emit_session_status(app: &AppHandle) {
    let state = app.state::<NetState>();
    let devices = state.connected_devices.lock().unwrap();
    let mediums = state.connection_mediums.lock().unwrap();
    let status = SessionStatus {
        active_connections: state.active_connections.load(Ordering::SeqCst),
        secure_sessions: state.secure_sessions.load(Ordering::SeqCst),
        connected_device_ids: devices.iter().cloned().collect(),
        device_mediums: mediums.clone(),
    };
    let _ = app.emit("session-status-changed", status);
}

#[tauri::command]
pub fn get_session_status(state: tauri::State<'_, NetState>) -> SessionStatus {
    let devices = state.connected_devices.lock().unwrap();
    let mediums = state.connection_mediums.lock().unwrap();
    SessionStatus {
        active_connections: state.active_connections.load(Ordering::SeqCst),
        secure_sessions: state.secure_sessions.load(Ordering::SeqCst),
        connected_device_ids: devices.iter().cloned().collect(),
        device_mediums: mediums.clone(),
    }
}

#[tauri::command]
pub async fn broadcast_clipboard_update(
    state: tauri::State<'_, NetState>,
    params: ClipboardUpdateParams,
) -> Result<(), String> {
    internal_broadcast_clipboard_update(&state, params, None).await
}

pub async fn internal_broadcast_clipboard_update(
    state: &NetState,
    params: ClipboardUpdateParams,
    exclude_session: Option<usize>,
) -> Result<(), String> {
    let request = serde_json::json!({
        "jsonrpc": "2.0",
        "method": "linksync.clipboard.update",
        "params": params,
        "id": Utc::now().timestamp_millis().to_string()
    });

    let payload = serde_json::to_vec(&request).map_err(|e| e.to_string())?;
    let senders = state.session_senders.lock().unwrap();
    
    println!(
        "[NETWORK] ⚡ Broadcasting clipboard content ({} chars) to {} active sessions...",
        params.content.len(),
        senders.len()
    );

    for (session_id, sender) in senders.iter() {
        if let Some(exclude) = exclude_session {
            if *session_id == exclude {
                continue;
            }
        }

        // Send to the session's mpsc channel
        if let Err(e) = sender.try_send(payload.clone()) {
            eprintln!("[NETWORK] ❌ Failed to send broadcast to session {}: {:?}", session_id, e);
        } else {
            println!("[NETWORK] 📤 Dispatched to session {}.", session_id);
        }
    }

    Ok(())
}

/// Standard JSON-RPC 2.0 Request format
#[derive(Debug, Deserialize)]
pub struct JsonRpcRequest {
    #[serde(default = "default_jsonrpc")]
    pub jsonrpc: String,
    pub method: String,
    #[serde(default)]
    pub params: Option<serde_json::Value>,
    #[serde(default)]
    pub id: serde_json::Value, // Changed from u64 to handle string IDs and nulls
}

fn default_jsonrpc() -> String {
    "2.0".to_string()
}

/// Standard JSON-RPC 2.0 Response format (Success)
#[derive(Debug, Serialize)]
pub struct JsonRpcResponse<T> {
    pub jsonrpc: String,
    pub result: T,
    pub id: serde_json::Value,
}

/// Standard JSON-RPC 2.0 Response format (Error)
#[derive(Debug, Serialize)]
pub struct JsonRpcErrorResponse {
    pub jsonrpc: String,
    pub error: JsonRpcErrorPayload,
    pub id: serde_json::Value,
}

#[derive(Debug, Serialize)]
pub struct JsonRpcErrorPayload {
    pub code: i32,
    pub message: String,
}

/// The specific payload for the pong response
#[derive(Debug, Serialize)]
pub struct PongResult {
    pub status: String,
    pub device_id: String,
    pub device_name: String,
    pub protocol_version: i32,
}

#[derive(Debug, Deserialize)]
pub struct PairInitParams {
    pub device_id: String,
    pub device_name: String,
    pub public_key: String,
    pub x_public_key: String,
    pub pairing_token: String,
}

#[derive(Debug, Serialize)]
pub struct PairSuccessResult {
    pub status: String,
    pub public_key: String,
    pub x_public_key: String,
    pub device_id: String,
    pub device_name: String,
}

#[derive(Debug, Serialize, Deserialize)]
pub struct HeartbeatParams {
    pub device_id: String,
    pub timestamp: i64,
}

#[derive(Debug, Serialize, Deserialize, Clone)]
pub struct ClipboardUpdateParams {
    pub content: String,
    pub mime: String,
    pub hash: String,
    pub timestamp: i64,
    pub origin_device: String,
}

use crate::crypto::SecureSession;


/// 🐛 BUG-11 FIX: Maximum concurrent TCP connections to prevent DoS
const MAX_CONNECTIONS: usize = 32;
/// Starts the TCP listener on port 12716.
/// This function is meant to be run in a background tokio task.
pub async fn start_tcp_listener(app_handle: AppHandle) -> Result<()> {
    let addr = "0.0.0.0:12716";
    let listener = TcpListener::bind(addr)
        .await
        .context("Failed to bind to TCP port 12716")?;

    // BUG-11 FIX: Semaphore limits concurrent connections
    let semaphore = Arc::new(Semaphore::new(MAX_CONNECTIONS));

    println!("[NETWORK] LinkSync Core Protocol listening on {}", addr);

    loop {
        // Accept incoming connections
        match listener.accept().await {
            Ok((stream, client_addr)) => {
                let permit = match semaphore.clone().try_acquire_owned() {
                    Ok(p) => p,
                    Err(_) => {
                        eprintln!("SECURITY: Connection limit ({}) reached. Rejecting connection from: {}", MAX_CONNECTIONS, client_addr);
                        continue;
                    }
                };

                println!(
                    "[NETWORK] >>> New connection accepted from: {}",
                    client_addr
                );

                // Spawn a new asynchronous task for each connection
                let app_handle_clone = app_handle.clone();
                let net_state = app_handle.state::<NetState>();
                net_state.active_connections.fetch_add(1, Ordering::SeqCst);

                tokio::spawn(async move {
                    let mut session_was_secure = false; // Track if this session became secure
                    if let Err(e) = handle_connection(stream, app_handle_clone.clone(), &mut session_was_secure).await {
                        eprintln!("Error handling connection from {}: {:?}", client_addr, e);
                    }

                    let net_state = app_handle_clone.state::<NetState>();
                    if session_was_secure {
                        net_state.secure_sessions.fetch_sub(1, Ordering::SeqCst);
                    }
                    net_state.active_connections.fetch_sub(1, Ordering::SeqCst);
                    
                    // ⚡ BROADCAST STATE CHANGE
                    emit_session_status(&app_handle_clone);
                    
                    println!("[NETWORK] Connection closed. Active connections: {}", net_state.active_connections.load(Ordering::SeqCst));
                    drop(permit); // Release the semaphore slot
                });
            }
            Err(e) => {
                eprintln!("Failed to accept incoming TCP connection: {:?}", e);
            }
        }
    }
}

/// Handles an individual TCP connection stream.
/// Reads incoming JSON lines and processes them.
async fn handle_connection(mut stream: TcpStream, app_handle: AppHandle, session_was_secure: &mut bool) -> Result<()> {
    // BUG-03 FIX: TCP Keep-Alive
    if let Ok(()) = socket2::SockRef::from(&stream).set_tcp_keepalive(
        &socket2::TcpKeepalive::new().with_time(std::time::Duration::from_secs(60)),
    ) {
        // Keep-alive configured successfully
    }

    let (reader_stream, mut writer) = stream.split();
    let mut reader = BufReader::new(reader_stream);
    
    // Create broadast channel for this session
    let (tx, mut rx) = tokio::sync::mpsc::channel::<Vec<u8>>(32);
    
    // Register sender in NetState with unique ID
    let session_id = {
        let net_state = app_handle.state::<NetState>();
        let id = net_state.next_session_id.fetch_add(1, Ordering::SeqCst);
        let mut senders = net_state.session_senders.lock().unwrap();
        senders.insert(id, tx.clone());
        id
    };

    let mut session: Option<SecureSession> = None;
    let mut session_is_secure = false;
    let mut current_device_id: Option<String> = None;

    // BUG-H5 FIX: Rate limit pairing attempts per connection
    let mut pair_attempts: u32 = 0;
    const MAX_PAIR_ATTEMPTS: u32 = 5;

    loop {
        tokio::select! {
            // Outbound: Handle messages from the broadcast channel
            Some(payload) = rx.recv() => {
                // Only send broadcast if session is secure (for privacy)
                if let Some(ref s) = session {
                    match s.encrypt(&payload) {
                        Ok(final_bytes) => {
                        if let Err(e) = writer.write_u32(final_bytes.len() as u32).await {
                            eprintln!("[NETWORK] Failed to write broadcast length: {:?}", e);
                            break;
                        }

                        // ⚡ FIX: Chunked transmission for TCP to prevent reset on Hotspots
                        const CHUNK_SIZE: usize = 16384; 
                        let mut success = true;
                        for chunk in final_bytes.chunks(CHUNK_SIZE) {
                            if let Err(e) = writer.write_all(chunk).await {
                                eprintln!("[NETWORK] Failed to write broadcast chunk: {:?}", e);
                                success = false;
                                break;
                            }
                        }
                        if !success { break; }
                        let _ = writer.flush().await;
                        }
                        Err(e) => eprintln!("[NETWORK] Failed to encrypt broadcast: {:?}", e),
                    }
                } else {
                    eprintln!("[NETWORK] ⚠️ DATA DROP: Broadcast received for session {}, but session is NOT secure. Keys likely mismatched after reinstallation. Please re-pair your device.", session_id);
                }
            }

            // Inbound: Handle incoming JSON-RPC requests
            length_res = tokio::time::timeout(tokio::time::Duration::from_secs(30), reader.read_u32()) => {
                let payload_length = match length_res {
                    Ok(Ok(len)) => len as usize,
                    Ok(Err(e)) => {
                        println!("[NETWORK] Client disconnected (EOF/Error): {:?}", e);
                        break;
                    }
                    Err(_) => {
                        eprintln!("[NETWORK] Connection timed out after 30s without heartbeat. Dropping.");
                        break;
                    }
                };


                if payload_length > 50 * 1024 * 1024 {
                    eprintln!("SECURITY: Payload too large ({} bytes). Dropping.", payload_length);
                    break;
                }

                let mut buf = bytes::BytesMut::zeroed(payload_length);
                if let Err(_) = tokio::time::timeout(tokio::time::Duration::from_secs(30), reader.read_exact(&mut buf)).await {
                    eprintln!("SECURITY: read_exact timeout.");
                    break;
                }

                let decrypted = if let Some(ref s) = session {
                    match s.decrypt(&buf) {
                        Ok(bytes) => Some(bytes),
                        Err(_) => {
                            eprintln!("[NETWORK] ❌ DECRYPTION FAILURE: Received garbage from device {}. Keys likely mismatched. RE-PAIRING REQUIRED.", current_device_id.as_deref().unwrap_or("unknown"));
                            None
                        }
                    }
                } else {
                    None
                };

                let final_json = match decrypted {
                    Some(bytes) => bytes,
                    None => {
                        // If we have an active session, we SHOULD NOT be receiving plaintext.
                        if session.is_some() {
                            eprintln!("[NETWORK] ⚠️ Unexpected plaintext received while session is active.");
                            continue;
                        }
                        buf.to_vec()
                    }
                };

                let line = match String::from_utf8(final_json) {
                    Ok(s) => s,
                    Err(_) => {
                        eprintln!("Invalid UTF-8");
                        break;
                    }
                };

                // Process the incoming JSON-RPC request
                match serde_json::from_str::<JsonRpcRequest>(&line) {
                    Ok(request) => {
                        if request.method == "linksync.ping" {
                            println!("[NETWORK] <<< Received Ping request: {:?}", request.params);

                            // Get Identity from Tauri State
                            let identity = app_handle.state::<IdentityManager>();

                            // Construct the Pong response matching protocol.md
                            let pong = JsonRpcResponse {
                                jsonrpc: "2.0".to_string(),
                                result: PongResult {
                                    status: "linksync.pong".to_string(),
                                    device_id: identity.get_device_id().to_string(),
                                    device_name: identity.get_device_name().to_string(),
                                    protocol_version: 1,
                                },
                                id: request.id.clone(),
                            };

                            // ⚡ FIX: Defer session resumption until AFTER Pong is sent to stay in sync with Android
                            let mut pending_session = None;

                            // Track this device as connected and refresh medium
                            if let Some(ref params) = request.params {
                                if let Some(id) = params.get("device_id").and_then(|v| v.as_str()) {
                                    let net_state = app_handle.state::<NetState>();
                                    let db = app_handle.state::<DbManager>();
                                    
                                    if session.is_none() {
                                        if let Ok(Some(trusted)) = db.get_trusted_device(id).await {
                                            println!("[NETWORK] 📌 Device {} is TRUSTED. Resuming session...", trusted.device_name);
                                            match identity.derive_shared_secret(&trusted.x_public_key) {
                                                Ok(secret) => {
                                                    println!("[NETWORK] 🔑 Derived shared secret (first 4 bytes): {:02x?}", &secret[0..4]);
                                                    pending_session = Some(SecureSession::new(secret));
                                                    println!("[NETWORK] 🕒 Session upgrade pending (deferring after Pong) for {}", trusted.device_name);
                                                }
                                                Err(e) => eprintln!("[NETWORK] Failed to prepare session for {}: {:?}", trusted.device_name, e),
                                            }
                                        }
                                    }

                                    {
                                        let mut devices = net_state.connected_devices.lock().unwrap();
                                        if !devices.contains(id) {
                                            devices.insert(id.to_string());
                                        }
                                    }
                                    {
                                        let mut mediums = net_state.connection_mediums.lock().unwrap();
                                        mediums.insert(id.to_string(), "Wi-Fi".to_string());
                                    }
                                    current_device_id = Some(id.to_string());
                                }
                            }

                            let response_line = serde_json::to_string(&pong)
                                .context("Failed to serialize pong response")?;
                            let bytes = response_line.into_bytes();

                            // 🔒 Task 2.3: Encrypt if session is active
                            let final_bytes = if let Some(ref s) = session {
                                s.encrypt(&bytes)?
                            } else {
                                bytes
                            };

                            // Prefix the response with the exact u32 byte-length
                            writer.write_u32(final_bytes.len() as u32).await?;
                            
                            // ⚡ FIX: Chunked transmission for stability
                            const CHUNK_SIZE: usize = 16384;
                            for chunk in final_bytes.chunks(CHUNK_SIZE) {
                                writer.write_all(chunk).await?;
                            }

                            writer.flush().await.context("Failed to flush TCP stream")?;

                            println!("Sent Pong response.");

                            // ⚡ FIX: Apply deferred session upgrade AFTER the plaintext Pong is sent
                            if let Some(ps) = pending_session {
                                session = Some(ps);
                                session_is_secure = true;
                                println!("[NETWORK] 🔒 Session UPGRADED via stored keys.");

                                // ⚡ FIX: Update global state and BROADCAST so UI reflects the secure session
                                let net_state = app_handle.state::<NetState>();
                                net_state.secure_sessions.fetch_add(1, Ordering::SeqCst);
                                *session_was_secure = true;
                                emit_session_status(&app_handle);
                            } else {
                                // Even if not secure yet (standard Ping), broadcast the new connection
                                emit_session_status(&app_handle);
                            }
                        } else if request.method == "linksync.pair_init" {
                            println!("[NETWORK] <<< Received PairInit request");

                            // BUG-H5 FIX: Rate limit pairing attempts
                            pair_attempts += 1;
                            if pair_attempts > MAX_PAIR_ATTEMPTS {
                                eprintln!(
                                    "SECURITY: Too many pairing attempts ({}). Dropping connection.",
                                    pair_attempts
                                );
                                let err_response = JsonRpcErrorResponse {
                                    jsonrpc: "2.0".to_string(),
                                    error: JsonRpcErrorPayload {
                                        code: -32003,
                                        message: "Too many pairing attempts. Reconnect to try again."
                                            .to_string(),
                                    },
                                    id: request.id,
                                };
                                let err_line = serde_json::to_string(&err_response)?;
                                let bytes = err_line.into_bytes();
                                writer.write_u32(bytes.len() as u32).await?;
                                writer.write_all(&bytes).await?;
                                writer.flush().await?;
                                break; // Drop the connection
                            }

                            let params: PairInitParams =
                                serde_json::from_value(request.params.clone().unwrap_or_default())
                                    .context("Failed to parse pair_init params")?;

                            // Track this device as connected (Pairing stage)
                            if current_device_id.as_deref() != Some(&params.device_id) {
                                let net_state = app_handle.state::<NetState>();
                                let mut devices = net_state.connected_devices.lock().unwrap();
                                devices.insert(params.device_id.clone());
                                current_device_id = Some(params.device_id.clone());
                            }

                            let identity = app_handle.state::<IdentityManager>();
                            let db = app_handle.state::<DbManager>();

                            // 🔒 Task 2.5: Pinning Check (Pre-Validation)
                            if let Ok(Some(existing)) = db.get_trusted_device(&params.device_id).await {
                                if existing.public_key != params.public_key {
                                    println!(
                                        "[NETWORK] ⚠️ SECURITY ALERT: Public Key Mismatch for {}",
                                        params.device_name
                                    );
                                    let err_response = JsonRpcErrorResponse {
                                        jsonrpc: "2.0".to_string(),
                                        error: JsonRpcErrorPayload {
                                            code: -32002,
                                            message: "Security Error: Device Public Key Mismatch (Impersonation Attempt)".to_string(),
                                        },
                                        id: request.id,
                                    };
                                    let err_line = serde_json::to_string(&err_response)?;
                                    let bytes = err_line.into_bytes();
                                    writer.write_u32(bytes.len() as u32).await?;
                                    writer.write_all(&bytes).await?;
                                    writer.flush().await?;
                                    continue;
                                }
                            }

                            if identity.validate_pairing_token(&params.pairing_token) {
                                println!(
                                    "[NETWORK] ✅ Pairing Token Validated for {}",
                                    params.device_name
                                );

                                // Construct success response
                                let response = JsonRpcResponse {
                                    jsonrpc: "2.0".to_string(),
                                    result: PairSuccessResult {
                                        status: "linksync.pair_success".to_string(),
                                        public_key: identity.get_public_key(),
                                        x_public_key: hex::encode(identity.get_x_public_key()),
                                        device_id: identity.get_device_id().to_string(),
                                        device_name: identity.get_device_name().to_string(),
                                    },
                                    id: request.id,
                                };

                                // 🔒 Task 2.4: Save Android device to trusted DB
                                let db = app_handle.state::<DbManager>();
                                let trusted_device = TrustedDevice {
                                    device_id: params.device_id.clone(),
                                    device_name: params.device_name.clone(),
                                    public_key: params.public_key.clone(),
                                    x_public_key: params.x_public_key.clone(),
                                    tls_fingerprint: None,
                                    last_seen: chrono::Utc::now(),
                                    connection_type: "LAN".to_string(), // TODO: Detect real type
                                };

                                if let Err(e) = db.add_trusted_device(trusted_device).await {
                                    eprintln!("[DB] Failed to save trusted device: {:?}", e);
                                } else {
                                    println!("[DB] ✅ Trusted device saved: {}", params.device_name);
                                }

                                let response_line = serde_json::to_string(&response)?;
                                let bytes = response_line.into_bytes();

                                // 🔒 Task 2.3: Encrypt if session is active (though pair_success is the last raw message)
                                let final_bytes = if let Some(ref s) = session {
                                    s.encrypt(&bytes)?
                                } else {
                                    bytes
                                };

                                writer.write_u32(final_bytes.len() as u32).await?;
                                
                                // ⚡ FIX: Chunked transmission
                                const CHUNK_SIZE: usize = 16384;
                                for chunk in final_bytes.chunks(CHUNK_SIZE) {
                                    writer.write_all(chunk).await?;
                                }
                                writer.flush().await?;

                                // 🔒 Task 2.3: UPGRADE SESSION AFTER SENDING PAIR_SUCCESS
                                let shared_secret = identity.derive_shared_secret(&params.x_public_key)?;
                                session = Some(SecureSession::new(shared_secret));

                                let net_state = app_handle.state::<NetState>();
                                net_state.secure_sessions.fetch_add(1, Ordering::SeqCst);
                                session_is_secure = true;
                                *session_was_secure = true;

                                println!("[NETWORK] 🚀 Session UPGRADED to Encrypted Mode");

                                identity.invalidate_token();
                                println!("[NETWORK] Sent PairSuccess. Token invalidated.");
                            } else {
                                println!(
                                    "[NETWORK] ❌ Invalid Pairing Token from {}",
                                    params.device_name
                                );
                                let err_response = JsonRpcErrorResponse {
                                    jsonrpc: "2.0".to_string(),
                                    error: JsonRpcErrorPayload {
                                        code: -32001,
                                        message: "Invalid or expired pairing token".to_string(),
                                    },
                                    id: request.id,
                                };

                                let err_line = serde_json::to_string(&err_response)?;
                                let bytes = err_line.into_bytes();
                                writer.write_u32(bytes.len() as u32).await?;
                                writer.write_all(&bytes).await?;
                                writer.flush().await?;
                            }
                        } else if request.method == "linksync.heartbeat" {
                            let params: HeartbeatParams =
                                serde_json::from_value(request.params.unwrap_or_default())
                                    .context("Failed to parse heartbeat params")?;

                            let db = app_handle.state::<DbManager>();
                            let identity = app_handle.state::<IdentityManager>();

                            // 🔒 Task E.6: Auth check for heartbeats
                            // Check if sender is in trusted DB and matches the packet ID
                            if let Ok(Some(mut device)) = db.get_trusted_device(&params.device_id).await {
                                // Update last_seen in DB
                                device.last_seen = chrono::Utc::now();
                                let _ = db.add_trusted_device(device).await;
                                println!("[NETWORK] ❤️ Heartbeat from {}", params.device_id);
                            } else {
                                eprintln!(
                                    "[NETWORK] ⚠️ REJECTED: Heartbeat from untrusted device: {}",
                                    params.device_id
                                );
                                continue; // Skip response for untrusted devices
                            }

                            // Standard Pong response to heartbeat
                            let pong = JsonRpcResponse {
                                jsonrpc: "2.0".to_string(),
                                result: PongResult {
                                    status: "linksync.pong".to_string(),
                                    device_id: identity.get_device_id().to_string(),
                                    device_name: identity.get_device_name().to_string(),
                                    protocol_version: 1,
                                },
                                id: request.id,
                            };
                            let response_line = serde_json::to_string(&pong)?;
                            let bytes = response_line.into_bytes();

                            let final_bytes = if let Some(ref s) = session {
                                s.encrypt(&bytes)?
                            } else {
                                bytes
                            };

                            writer.write_u32(final_bytes.len() as u32).await?;
                            
                            // ⚡ FIX: Chunked transmission
                            const CHUNK_SIZE: usize = 16384;
                            for chunk in final_bytes.chunks(CHUNK_SIZE) {
                                writer.write_all(chunk).await?;
                            }
                            writer.flush().await?;
                        } else if request.method == "linksync.clipboard.update" {
                            let params: ClipboardUpdateParams = serde_json::from_value(request.params.clone().unwrap_or_default())
                                .context("Failed to parse clipboard params")?;
                                
                            println!("[NETWORK] 📋 Incoming clipboard update: hash={} from={}", &params.hash[..8], params.origin_device);
                            println!("\n==================================================");
                            println!("[SYNC-IN] <<< RECEIVED FROM PHONE: \"{}\"", 
                                if params.content.len() > 30 { format!("{}...", &params.content[..30]) } else { params.content.clone() }
                            );
                            println!("==================================================\n");

                            if let Some(ref s) = session {
                                // 🔒 Task 3.5: Inject into system
                                let clipboard = app_handle.state::<Arc<ClipboardManager>>();
                                let result_msg = if let Err(e) = clipboard.inject_clipboard(params.content.clone(), params.hash.clone(), &params.mime) {
                                    let err_msg = format!("Injection failed: {:?}", e);
                                    eprintln!("[CLIPBOARD] {}", err_msg);
                                    Err(err_msg)
                                } else {
                                    // Save to history DB
                                    let db = app_handle.state::<DbManager>();
                                    let entry = ClipboardEntry {
                                        id: None,
                                        content: params.content.clone(),
                                        mime_type: params.mime.clone(),
                                        hash: params.hash.clone(),
                                        source_device: params.origin_device.clone(),

                                        timestamp: Utc::now(),
                                    };
                                    if let Err(e) = db.add_clipboard_entry(entry.clone()).await {
                                        let err_msg = format!("DB save failed: {:?}", e);
                                        eprintln!("[DB] {}", err_msg);
                                        Err(err_msg)
                                    } else {
                                        println!("[CLIPBOARD] ✅ Remote clip injected and saved.");
                                        
                                        // 🌐 Task 6.1: Notify frontend
                                        app_handle.emit("clipboard://update", entry.clone()).ok();
                                        
                                        // 🔄 Task 4.7: Broadcast to other connected devices (Reverse Flow Sync)
                                        // We exclude the current session to prevent sending it back to the sender.
                                        let app_clone = app_handle.clone();
                                        let broadcast_params = params.clone();
                                        tauri::async_runtime::spawn(async move {
                                            let net_state = app_clone.state::<NetState>();
                                            if let Err(e) = internal_broadcast_clipboard_update(&net_state, broadcast_params, Some(session_id)).await {
                                                eprintln!("[NETWORK] Broadcast to other devices failed: {}", e);
                                            }
                                        });

                                        Ok(())
                                    }
                                };

                                // Send JSON-RPC response
                                let response_bytes = match result_msg {
                                    Ok(_) => {
                                        let resp = JsonRpcResponse {
                                            jsonrpc: "2.0".to_string(),
                                            result: serde_json::json!({"status": "success"}),
                                            id: request.id,
                                        };
                                        serde_json::to_vec(&resp).unwrap()
                                    },
                                    Err(e) => {
                                        let resp = JsonRpcErrorResponse {
                                            jsonrpc: "2.0".to_string(),
                                            error: JsonRpcErrorPayload { code: -32003, message: e },
                                            id: request.id,
                                        };
                                        serde_json::to_vec(&resp).unwrap()
                                    }
                                };

                                let encrypted_resp = s.encrypt(&response_bytes)?;
                                writer.write_u32(encrypted_resp.len() as u32).await?;
                                
                                // ⚡ FIX: Chunked transmission for large clipboard responses
                                const CHUNK_SIZE: usize = 16384;
                                for chunk in encrypted_resp.chunks(CHUNK_SIZE) {
                                    writer.write_all(chunk).await?;
                                }
                                writer.flush().await?;
                            }
                        } else {
                            eprintln!("Unknown method received: {}", request.method);
                            // Send JSON-RPC Unknown Method Error (-32601)
                            let err_response = JsonRpcErrorResponse {
                                jsonrpc: "2.0".to_string(),
                                error: JsonRpcErrorPayload {
                                    code: -32601,
                                    message: format!("Method not found: {}", request.method),
                                },
                                id: request.id,
                            };

                            if let Ok(err_line) = serde_json::to_string(&err_response) {
                                let bytes = err_line.into_bytes();
                                let _ = writer.write_u32(bytes.len() as u32).await;
                                let _ = writer.write_all(&bytes).await;
                                let _ = writer.flush().await;
                            }
                        }
                    }
                    Err(e) => {
                        eprintln!("[NETWORK] Failed to parse JSON-RPC: {:?}", e);
                    }
                }
            }
        }
    }

    // Cleanup: Remove sender from NetState
    {
        let net_state = app_handle.state::<NetState>();
        let mut senders = net_state.session_senders.lock().unwrap();
        senders.remove(&session_id);
        
        if session_is_secure {
            net_state.secure_sessions.fetch_sub(1, Ordering::SeqCst);
        }
        
        println!("[NETWORK] Session {} removed. {} active senders remain.", session_id, senders.len());
        emit_session_status(&app_handle);
    }

    if let Some(id) = current_device_id {
        let net_state = app_handle.state::<NetState>();
        {
            let mut devices = net_state.connected_devices.lock().unwrap();
            devices.remove(&id);
        }
        {
            let mut mediums = net_state.connection_mediums.lock().unwrap();
            mediums.remove(&id);
        }
    }
    Ok(())
}
