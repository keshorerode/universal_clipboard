use anyhow::Result;
use tauri::{AppHandle, Manager, Emitter};
use tokio::sync::mpsc;
use windows::Devices::Bluetooth::Rfcomm::{RfcommServiceId, RfcommServiceProvider};
use windows::Devices::Bluetooth::Advertisement::{BluetoothLEAdvertisement, BluetoothLEAdvertisementPublisher};
use windows::Foundation::TypedEventHandler;
use windows::Networking::Sockets::{
    StreamSocketListener, StreamSocketListenerConnectionReceivedEventArgs,
};
use windows::Storage::Streams::DataWriter;

use crate::auth::IdentityManager;
use crate::crypto::SecureSession;
use crate::db::{DbManager, TrustedDevice};
use crate::network::{
    HeartbeatParams, JsonRpcErrorPayload, JsonRpcErrorResponse, JsonRpcRequest, JsonRpcResponse,
    NetState, PairInitParams, PairSuccessResult, PongResult, ClipboardUpdateParams,
    internal_broadcast_clipboard_update, emit_session_status,
};
use std::sync::atomic::Ordering;
use std::sync::Arc;
use crate::db::ClipboardEntry;
use chrono::Utc;
use once_cell::sync::OnceCell;
use tauri_plugin_notification::NotificationExt;

static CACHED_MAC: OnceCell<String> = OnceCell::new();

pub fn get_cached_bt_mac() -> Option<String> {
    CACHED_MAC.get().cloned()
}

// The official LinkSync BLE/RFCOMM Service UUID
const LINKSYNC_UUID: &str = "a1b2c3d4-e5f6-7890-abcd-119500c50c00";

pub fn start_bluetooth_listener(app_handle: AppHandle) -> Result<()> {
    let uuid = windows::core::GUID::from(LINKSYNC_UUID);
    let service_id = RfcommServiceId::FromUuid(uuid)?;

    println!("[NETWORK_BT] Creating RfcommServiceProvider...");
    
    // Background fetch MAC to avoid deadlock
    let app_handle_mac = app_handle.clone();
    tauri::async_runtime::spawn(async move {
        if let Some(mac) = crate::utils::get_local_bt_mac().await {
            println!("[NETWORK_BT] 🖥️ PC Bluetooth MAC Found: {}", mac);
            let _ = CACHED_MAC.set(mac);
        } else {
            println!("[NETWORK_BT] ⚠️ Could not determine PC Bluetooth MAC.");
        }
    });

    let provider: RfcommServiceProvider = RfcommServiceProvider::CreateAsync(&service_id)?.get()?;
    println!("[NETWORK_BT] RfcommServiceProvider created.");

    let listener = StreamSocketListener::new()?;
    println!("[NETWORK_BT] StreamSocketListener created.");

    // Create a channel to bridge WinRT event callbacks to tasks
    let (tx, mut rx) = mpsc::unbounded_channel();

    let app_clone = app_handle.clone();

    // Register connection received handler
    println!("[NETWORK_BT] Registering ConnectionReceived handler...");
    listener.ConnectionReceived(&TypedEventHandler::new(
        move |_sender: &Option<StreamSocketListener>,
              args: &Option<StreamSocketListenerConnectionReceivedEventArgs>| {
            println!("[NETWORK_BT] >>> Event fired: ConnectionReceived!");
            if let Some(args) = args {
                if let Ok(socket) = args.Socket() {
                    println!("[NETWORK_BT] >>> Socket obtained from args!");
                    let _ = tx.send(socket);
                } else {
                    eprintln!("[NETWORK_BT] >>> Failed to get socket from args!");
                }
            } else {
                eprintln!("[NETWORK_BT] >>> ConnectionReceived args are None!");
            }
            Ok(())
        },
    ))?;
    println!("[NETWORK_BT] ConnectionReceived handler registered.");

    // Bind listener
    println!("[NETWORK_BT] Binding listener to ServiceName...");
    let service_id_string = provider.ServiceId()?.AsString()?;
    listener.BindServiceNameAsync(&service_id_string)?.get()?;
    println!("[NETWORK_BT] Listener bound for Service ID: {}", service_id_string);

    // Start advertising the RFCOMM service
    println!("[NETWORK_BT] Starting RFCOMM advertising...");
    if let Err(e) = provider.StartAdvertising(&listener) {
        eprintln!("[NETWORK_BT] ❌ RFCOMM Advertising failed: {:?}", e);
    } else {
        println!("[NETWORK_BT] ✅ RFCOMM Advertising started successfully!");
    }
    
    // ⚡ FIX: Start BLE Broadcaster so Android BLE Scanner can find the PC
    println!("[NETWORK_BT] Starting BLE Advertisement...");
    let ble_adv = BluetoothLEAdvertisement::new()?;
    ble_adv.ServiceUuids()?.Append(uuid)?;
    
    // Optional: Add device name to BLE advertisement for better UX in UI
    let identity = app_handle.state::<IdentityManager>();
    ble_adv.SetLocalName(&windows::core::HSTRING::from(identity.get_device_name()))?;
    
    let publisher = BluetoothLEAdvertisementPublisher::Create(&ble_adv)?;
    if let Err(e) = publisher.Start() {
        eprintln!("[NETWORK_BT] ❌ BLE Advertisement failed: {:?}", e);
    } else {
        println!("[NETWORK_BT] ✅ BLE Advertisement started successfully!");
    }
    
    println!(
        "[NETWORK_BT] Bluetooth Core active (RFCOMM + BLE Beacon) on {}",
        LINKSYNC_UUID
    );

    // Process incoming connections
    while let Some(socket) = rx.blocking_recv() {
        println!("[NETWORK_BT] >>> New Bluetooth connection accepted");
        let app = app_clone.clone();

        // Spawn async task to handle the Bluetooth stream
        tauri::async_runtime::spawn(async move {
            if let Err(e) = handle_bt_connection_async(socket, app).await {
                eprintln!("[NETWORK_BT] Error handling connection: {:?}", e);
            }
        });
    }

    Ok(())
}

async fn handle_bt_connection_async(
    socket: windows::Networking::Sockets::StreamSocket,
    app_handle: AppHandle,
) -> Result<()> {
    use windows::Storage::Streams::{ByteOrder, DataReader, DataWriter, InputStreamOptions};

    let (reader, writer) = {
        let input = socket.InputStream()?;
        let output = socket.OutputStream()?;

        let reader = DataReader::CreateDataReader(&input)?;
        reader.SetInputStreamOptions(InputStreamOptions::Partial)?;
        reader.SetByteOrder(ByteOrder::BigEndian)?; // Android uses BigEndian

        let writer = DataWriter::CreateDataWriter(&output)?;
        writer.SetByteOrder(ByteOrder::BigEndian)?;

        (reader, writer)
    };

    println!("[NETWORK_BT] Communication upgraded to Big-Endian for Android compatibility.");

    let net_state = app_handle.state::<NetState>();
    net_state.active_connections.fetch_add(1, Ordering::SeqCst);

    let mut current_device_id: Option<String> = None;
    let mut session: Option<SecureSession> = None;
    let mut session_is_secure = false;
    let mut pair_attempts: u32 = 0;
    const MAX_PAIR_ATTEMPTS: u32 = 5;

    let session_id = {
        let net_state = app_handle.state::<NetState>();
        net_state.next_session_id.fetch_add(1, std::sync::atomic::Ordering::SeqCst)
    };
    let (tx, mut rx) = tokio::sync::mpsc::channel::<Vec<u8>>(10);
    
    // Store the sender in NetState so other threads can broadcast to this session
    {
        let net_state = app_handle.state::<NetState>();
        let mut senders = net_state.session_senders.lock().unwrap();
        senders.insert(session_id, tx);
        println!("[NETWORK_BT] Session {} connected. {} active senders.", session_id, senders.len());
    }

    let mut session_was_secure = false; // Track locally to handle cleanup
    
    let (read_tx, mut read_rx) = tokio::sync::mpsc::channel::<Vec<u8>>(100);
    let reader_clone = reader.clone();
    std::thread::spawn(move || {
        loop {
            let loaded = match reader_clone.LoadAsync(4).and_then(|op| op.get()) {
                Ok(l) => l,
                Err(e) => { eprintln!("[NETWORK_BT] Read header error: {:?}", e); break; }
            };

            if loaded == 0 {
                println!("[NETWORK_BT] Connection closed by client.");
                break;
            }
            if loaded < 4 {
                eprintln!("[NETWORK_BT] Incomplete frame header received ({} bytes)", loaded);
                break;
            }

            let payload_length = match reader_clone.ReadUInt32() {
                Ok(len) => len,
                Err(e) => { eprintln!("ReadUInt32 err: {:?}", e); break; }
            };

            if payload_length > 10 * 1024 * 1024 {
                eprintln!("SECURITY: BT payload exceeded 10MB limit. Dropping connection.");
                break;
            }

            let mut buf = vec![0u8; payload_length as usize];
            let mut loaded_payload = 0;
            
            while loaded_payload < payload_length {
                // ⚡ FIX: Limit loading to 16KB chunks to prevent WinRT timeout and buffer overflow
                let chunk_to_load = std::cmp::min(16384, payload_length - loaded_payload);
                
                let actual = match reader_clone.LoadAsync(chunk_to_load).and_then(|op| op.get()) {
                    Ok(a) => a,
                    Err(e) => { 
                        eprintln!("[NETWORK_BT] Payload load err: {:?}", e); 
                        break; 
                    }
                };
                
                if actual == 0 {
                    eprintln!("[NETWORK_BT] Connection closed during payload read");
                    return;
                }

                // ⚡ CRITICAL FIX: Read bytes IMMEDIATELY into our Rust Vec
                // This prevents the internal WinRT DataReader buffer from overflowing on large payloads (images)
                let start = loaded_payload as usize;
                let end = (loaded_payload + actual) as usize;
                if let Err(e) = reader_clone.ReadBytes(&mut buf[start..end]) {
                    eprintln!("[NETWORK_BT] ReadBytes err: {:?}", e);
                    break;
                }
                
                loaded_payload += actual;
            }

            if loaded_payload == payload_length {
                if payload_length > 100_000 {
                    println!("[NETWORK_BT] <<< Received large payload: {} bytes", payload_length);
                }
                
                if read_tx.blocking_send(buf).is_err() {
                    break; // main task exited
                }
            } else {
                eprintln!("[NETWORK_BT] Incomplete payload read: {}/{}", loaded_payload, payload_length);
                break;
            }
        }
    });

    let res: Result<(), anyhow::Error> = async {
        loop {
            tokio::select! {
                // 📤 Outgoing Broadcasts
                Some(payload) = rx.recv() => {
                    let final_payload = if let Some(ref s) = session {
                        s.encrypt(&payload)?
                    } else {
                        payload
                    };
                    
                    writer.WriteUInt32(final_payload.len() as u32)?;
                    
                    // ⚡ CRITICAL FIX: Stabilized transmission for Bluetooth
                    // Use 8KB chunks and add a 20ms pause between them.
                    // This prevents 'Connection Aborted' (0x80072745) on the Android side.
                    const CHUNK_SIZE: usize = 8192; 
                    if final_payload.len() <= CHUNK_SIZE {
                        writer.WriteBytes(&final_payload)?;
                        tokio::task::block_in_place(|| -> Result<(), anyhow::Error> {
                            writer.StoreAsync()?.get()?;
                            Ok(())
                        })?;
                    } else {
                        for chunk in final_payload.chunks(CHUNK_SIZE) {
                            writer.WriteBytes(chunk)?;
                            tokio::task::block_in_place(|| -> Result<(), anyhow::Error> {
                                writer.StoreAsync()?.get()?;
                                Ok(())
                            })?;
                            // 🏁 Stutter delay to allow radio to drain
                            tokio::time::sleep(std::time::Duration::from_millis(20)).await;
                        }
                    }
                }
                
                // 📥 Incoming Messages
                Some(buf) = read_rx.recv() => {
                    // Decrypt if session is active
                    let decrypted_bytes = if let Some(ref s) = session {
                        match s.decrypt(&buf) {
                            Ok(d) => d,
                            Err(e) => {
                                eprintln!("[NETWORK_BT] Decryption failed, dropping packet: {:?}", e);
                                continue;
                            }
                        }
                    } else {
                        buf
                    };

                    let line = match String::from_utf8(decrypted_bytes) {
                        Ok(s) => s,
                        Err(e) => {
                            eprintln!("[NETWORK_BT] Invalid UTF-8 in BT stream: {:?}", e);
                            continue;
                        }
                    };
                    
                    // Logic from before...
            // Log with sensitive fields redacted
            {
                let sanitized = if let Ok(mut v) = serde_json::from_str::<serde_json::Value>(&line)
                {
                    if let Some(params) = v.get_mut("params").and_then(|p| p.as_object_mut()) {
                        for key in &["pairing_token", "public_key", "x_public_key"] {
                            if params.contains_key(*key) {
                                params.insert(
                                    key.to_string(),
                                    serde_json::Value::String("[REDACTED]".to_string()),
                                );
                            }
                        }
                    }
                    serde_json::to_string(&v).unwrap_or_else(|_| "[unparseable]".to_string())
                } else {
                    format!("[non-JSON, {} bytes]", line.len())
                };
                println!("[NETWORK_BT] <<< {}", sanitized);
            }

            // Parse as proper JSON-RPC
            match serde_json::from_str::<JsonRpcRequest>(&line) {
                Ok(request) => {
                    if request.method == "linksync.ping" {
                        println!(
                            "[NETWORK_BT] <<< Received Ping request: {:?}",
                            request.params
                        );

                        let identity = app_handle.state::<IdentityManager>();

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

                        // Track device
                        if let Some(ref params) = request.params {
                            if let Some(id) = params.get("device_id").and_then(|v| v.as_str()) {
                                let db = app_handle.state::<DbManager>();
                                
                                if session.is_none() {
                                    if let Ok(Some(trusted)) = db.get_trusted_device(id).await {
                                        println!("[NETWORK_BT] 📌 Device {} is TRUSTED. Resuming session...", trusted.device_name);
                                        match identity.derive_shared_secret(&trusted.x_public_key) {
                                            Ok(secret) => {
                                                println!("[NETWORK_BT] 🔑 Derived shared secret (first 4 bytes): {:02x?}", &secret[0..4]);
                                                pending_session = Some(SecureSession::new(secret));
                                                println!("[NETWORK_BT] 🕒 Session upgrade pending (deferring after Pong) for {}", trusted.device_name);
                                            }
                                            Err(e) => eprintln!("[NETWORK_BT] Failed to prepare session for {}: {:?}", trusted.device_name, e),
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
                                    mediums.insert(id.to_string(), "Bluetooth".to_string());
                                }
                                current_device_id = Some(id.to_string());
                            }
                        }

                        let response_line = serde_json::to_string(&pong)?;
                        let bytes = response_line.into_bytes();

                        let final_bytes = if let Some(ref s) = session {
                            s.encrypt(&bytes)?
                        } else {
                            bytes
                        };

                        writer.WriteUInt32(final_bytes.len() as u32)?;
                        
                        // ⚡ FIX: Chunked transmission for consistency
                        const CHUNK_SIZE: usize = 16384;
                        for chunk in final_bytes.chunks(CHUNK_SIZE) {
                            writer.WriteBytes(chunk)?;
                            writer.StoreAsync()?.get()?;
                        }

                        println!("[NETWORK_BT] Sent Pong response.");

                        // ⚡ FIX: Apply deferred session upgrade AFTER the plaintext Pong is sent
                        if let Some(ps) = pending_session {
                            session = Some(ps);
                            session_is_secure = true;
                            session_was_secure = true; // Mark as secure for cleanup logic
                            println!("[NETWORK_BT] 🔒 Session UPGRADED via stored keys.");

                            // UPDATE GLOBAL STATE
                            net_state.secure_sessions.fetch_add(1, Ordering::SeqCst);
                            
                            // ⚡ BROADCAST STATE CHANGE
                            emit_session_status(&app_handle);
                        } else {
                            // Even if not secure, broadcast that we are linked
                            emit_session_status(&app_handle);
                        }
                    } else if request.method == "linksync.pair_init" {
                        println!("[NETWORK_BT] <<< Received PairInit request");

                        pair_attempts += 1;
                        if pair_attempts > MAX_PAIR_ATTEMPTS {
                            eprintln!(
                                "SECURITY: Too many BT pairing attempts ({}). Dropping.",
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
                            writer.WriteUInt32(bytes.len() as u32)?;
                            writer.WriteBytes(&bytes)?;
                            writer.StoreAsync()?.get()?;
                            break;
                        }

                        let params: PairInitParams = match request.params.clone() {
                            Some(v) => match serde_json::from_value(v) {
                                Ok(p) => p,
                                Err(e) => {
                                    eprintln!("[NETWORK_BT] Invalid pair_init params: {:?}", e);
                                    let err_response = JsonRpcErrorResponse {
                                        jsonrpc: "2.0".to_string(),
                                        error: JsonRpcErrorPayload {
                                            code: -32602,
                                            message: format!("Invalid params: {}", e),
                                        },
                                        id: request.id,
                                    };
                                    if let Ok(err_line) = serde_json::to_string(&err_response) {
                                        let bytes = err_line.into_bytes();
                                        let _ = writer.WriteUInt32(bytes.len() as u32);
                                        let _ = writer.WriteBytes(&bytes);
                                        if let Ok(op) = writer.StoreAsync() {
                                            let _ = op.get();
                                        }
                                    }
                                    continue;
                                }
                            },
                            None => {
                                eprintln!("[NETWORK_BT] pair_init missing params");
                                let err_response = JsonRpcErrorResponse {
                                    jsonrpc: "2.0".to_string(),
                                    error: JsonRpcErrorPayload {
                                        code: -32602,
                                        message: "Missing params for pair_init".to_string(),
                                    },
                                    id: request.id,
                                };
                                if let Ok(err_line) = serde_json::to_string(&err_response) {
                                    let bytes = err_line.into_bytes();
                                    let _ = writer.WriteUInt32(bytes.len() as u32);
                                    let _ = writer.WriteBytes(&bytes);
                                    if let Ok(op) = writer.StoreAsync() {
                                        let _ = op.get();
                                    }
                                }
                                continue;
                            }
                        };

                        // Track device
                        if current_device_id.as_deref() != Some(&params.device_id) {
                            let mut devices = net_state.connected_devices.lock().unwrap();
                            devices.insert(params.device_id.clone());
                            current_device_id = Some(params.device_id.clone());
                        }

                        let identity = app_handle.state::<IdentityManager>();
                        let db = app_handle.state::<DbManager>();

                        // Pinning check
                        if let Ok(Some(existing)) =
                            db.get_trusted_device(&params.device_id).await
                        {
                            if existing.public_key != params.public_key {
                                println!(
                                    "[NETWORK_BT] ⚠️ SECURITY ALERT: Public Key Mismatch for {}",
                                    params.device_name
                                );
                                let err_response = JsonRpcErrorResponse {
                                    jsonrpc: "2.0".to_string(),
                                    error: JsonRpcErrorPayload {
                                        code: -32002,
                                        message: "Security Error: Device Public Key Mismatch"
                                            .to_string(),
                                    },
                                    id: request.id,
                                };
                                let err_line = serde_json::to_string(&err_response)?;
                                let bytes = err_line.into_bytes();
                                writer.WriteUInt32(bytes.len() as u32)?;
                                writer.WriteBytes(&bytes)?;
                                writer.StoreAsync()?.get()?;
                                continue;
                            }
                        }

                        if identity.validate_pairing_token(&params.pairing_token) {
                            println!(
                                "[NETWORK_BT] ✅ Pairing Token Validated for {}",
                                params.device_name
                            );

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

                            // Save to trusted DB
                            let trusted_device = TrustedDevice {
                                device_id: params.device_id.clone(),
                                device_name: params.device_name.clone(),
                                public_key: params.public_key.clone(),
                                x_public_key: params.x_public_key.clone(),
                                tls_fingerprint: None,
                                last_seen: chrono::Utc::now(),
                                connection_type: "Bluetooth".to_string(),
                            };

                            if let Err(e) = db.add_trusted_device(trusted_device).await {
                                eprintln!("[DB] Failed to save trusted device: {:?}", e);
                            } else {
                                println!("[DB] ✅ Trusted device saved: {}", params.device_name);
                            }

                            let response_line = serde_json::to_string(&response)?;
                            let bytes = response_line.into_bytes();

                            // Send unencrypted (session upgrades AFTER this message)
                            writer.WriteUInt32(bytes.len() as u32)?;
                            writer.WriteBytes(&bytes)?;
                            writer.StoreAsync()?.get()?;

                            // Upgrade session
                            let shared_secret =
                                identity.derive_shared_secret(&params.x_public_key)?;
                            session = Some(SecureSession::new(shared_secret));
                            println!("[NETWORK_BT] 🚀 Session UPGRADED to Encrypted Mode");

                            identity.invalidate_token();
                            println!("[NETWORK_BT] Sent PairSuccess. Token invalidated.");
                        } else {
                            println!(
                                "[NETWORK_BT] ❌ Invalid Pairing Token from {}",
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
                            writer.WriteUInt32(bytes.len() as u32)?;
                            writer.WriteBytes(&bytes)?;
                            writer.StoreAsync()?.get()?;
                        }
                    } else if request.method == "linksync.heartbeat" {
                        let params: HeartbeatParams = match request.params {
                            Some(v) => match serde_json::from_value(v) {
                                Ok(p) => p,
                                Err(e) => {
                                    eprintln!("[NETWORK_BT] Invalid heartbeat params: {:?}", e);
                                    continue;
                                }
                            },
                            None => {
                                eprintln!("[NETWORK_BT] Heartbeat missing params");
                                continue;
                            }
                        };

                        let db = app_handle.state::<DbManager>();
                        let identity = app_handle.state::<IdentityManager>();

                        // Auth check: only accept heartbeats from trusted devices
                        if let Ok(Some(mut device)) =
                            db.get_trusted_device(&params.device_id).await
                        {
                            device.last_seen = chrono::Utc::now();
                            let _ = db.add_trusted_device(device).await;
                            println!("[NETWORK_BT] ❤️ Heartbeat from {}", params.device_id);
                        } else {
                            eprintln!(
                                "[NETWORK_BT] ⚠️ REJECTED: Heartbeat from untrusted device: {}",
                                params.device_id
                            );
                            continue;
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

                        writer.WriteUInt32(final_bytes.len() as u32)?;
                        writer.WriteBytes(&final_bytes)?;
                        writer.StoreAsync()?.get()?;
                    } else if request.method == "linksync.clipboard.update" {
                        let params: ClipboardUpdateParams = match request.params.clone() {
                            Some(v) => match serde_json::from_value(v) {
                                Ok(p) => p,
                                Err(e) => {
                                    eprintln!("[NETWORK_BT] Invalid clipboard params: {:?}", e);
                                    continue;
                                }
                            },
                            None => {
                                eprintln!("[NETWORK_BT] Clipboard missing params");
                                continue;
                            }
                        };

                        println!("\n==================================================");
                        println!("[SYNC-IN] <<< RECEIVED FROM PHONE (BT): \"{}\"", 
                            if params.content.len() > 30 { format!("{}...", &params.content[..30]) } else { params.content.clone() }
                        );
                        println!("==================================================\n");

                        // 🔒 Inject into system
                        let clipboard = app_handle.state::<Arc<crate::clipboard::ClipboardManager>>();
                        let result_msg = if let Err(e) = clipboard.inject_clipboard(params.content.clone(), params.hash.clone(), &params.mime) {
                            let err_msg = format!("Injection failed: {:?}", e);
                            eprintln!("[CLIPBOARD_BT] {}", err_msg);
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
                                eprintln!("[DB_BT] {}", err_msg);
                                Err(err_msg)
                            } else {
                                println!("[CLIPBOARD_BT] ✅ Remote clip injected and saved.");
                                
                                // 🌐 Notify frontend
                                app_handle.emit("clipboard://update", entry.clone()).ok();
                                
                                // 🔄 Broadcast to other connected devices
                                let app_clone = app_handle.clone();
                                let broadcast_params = params.clone();
                                tauri::async_runtime::spawn(async move {
                                    let net_state = app_clone.state::<NetState>();
                                    if let Err(e) = internal_broadcast_clipboard_update(&net_state, broadcast_params, Some(session_id)).await {
                                        eprintln!("[NETWORK_BT] Broadcast to other devices failed: {}", e);
                                    }
                                });

                                // 🔔 Notifications disabled as requested for PC silence
                                /*
                                let app = app_handle.clone();
                                let content_preview = if params.content.len() > 50 {
                                    format!("{}...", &params.content[..50])
                                } else {
                                    params.content.clone()
                                };
                                
                                let is_large = params.content.len() > 5000;
                                let title = if is_large { "Large Clipboard Received" } else { "Clipboard Synced (BT)" };
                                let body = if is_large {
                                    format!("Received {} characters from {}", params.content.len(), params.origin_device)
                                } else {
                                    format!("From {}: {}", params.origin_device, content_preview)
                                };

                                app.notification()
                                    .builder()
                                    .title(title)
                                    .body(body)
                                    .show()
                                    .ok();
                                */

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

                        let encrypted_resp = if let Some(ref s) = session {
                            s.encrypt(&response_bytes)?
                        } else {
                            response_bytes
                        };
                        writer.WriteUInt32(encrypted_resp.len() as u32)?;
                        
                        // ⚡ FIX: Chunked transmission for response
                        const CHUNK_SIZE: usize = 16384;
                        for chunk in encrypted_resp.chunks(CHUNK_SIZE) {
                            writer.WriteBytes(chunk)?;
                            writer.StoreAsync()?.get()?;
                        }
                    } else {
                        eprintln!("[NETWORK_BT] Unknown method: {}", request.method);
                        let err_response = JsonRpcErrorResponse {
                            jsonrpc: "2.0".to_string(),
                            error: JsonRpcErrorPayload {
                                code: -32601,
                                message: format!("Method not found: {}", request.method),
                            },
                            id: request.id,
                        };
                        let err_line = serde_json::to_string(&err_response)?;
                        let bytes = err_line.into_bytes();
                        writer.WriteUInt32(bytes.len() as u32)?;
                        writer.WriteBytes(&bytes)?;
                        writer.StoreAsync()?.get()?;
                    }
                }
                Err(e) => {
                    eprintln!("[NETWORK_BT] Failed to parse JSON-RPC request: {:?}", e);
                    let err_response = JsonRpcErrorResponse {
                        jsonrpc: "2.0".to_string(),
                        error: JsonRpcErrorPayload {
                            code: -32700,
                            message: "Parse error: Invalid JSON".to_string(),
                        },
                        id: serde_json::Value::Null,
                    };
                    if let Ok(err_line) = serde_json::to_string(&err_response) {
                        let bytes = err_line.into_bytes();
                        let _ = writer.WriteUInt32(bytes.len() as u32);
                        let _ = writer.WriteBytes(&bytes);
                        if let Ok(op) = writer.StoreAsync() {
                            tokio::task::block_in_place(|| {
                                let _ = op.get();
                            });
                        }
                    }
                }
            }
        }
        }
        }
        Ok(())
    }.await;
    
    // Process the result if needed or handle errors
    if let Err(e) = res {
        eprintln!("[NETWORK_BT] Session error: {:?}", e);
    }

    // Cleanup: Remove sender from NetState
    {
        let net_state = app_handle.state::<NetState>();
        let mut senders = net_state.session_senders.lock().unwrap();
        senders.remove(&session_id);
        println!("[NETWORK_BT] Session {} removed. {} active senders remain.", session_id, senders.len());
    }

    // Cleanup
    net_state.active_connections.fetch_sub(1, Ordering::SeqCst);
    if session_was_secure {
        net_state.secure_sessions.fetch_sub(1, Ordering::SeqCst);
    }
    if let Some(id) = current_device_id {
        let mut devices = net_state.connected_devices.lock().unwrap();
        devices.remove(&id);
        let mut mediums = net_state.connection_mediums.lock().unwrap();
        if let Some(m) = mediums.get(&id) {
            if m == "Bluetooth" {
                mediums.remove(&id);
            }
        }
    }

    // ⚡ BROADCAST STATE CHANGE (Cleanup)
    emit_session_status(&app_handle);

    Ok(())
}
