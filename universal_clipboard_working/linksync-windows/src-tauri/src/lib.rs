mod auth;
mod clipboard;
mod crypto;
mod db;
mod discovery;
mod network;
mod network_bt;
mod utils;

use clipboard::ClipboardManager;
use std::sync::Arc;

use discovery::DiscoveryManager;
use once_cell::sync::Lazy;
use tauri::{Manager, Listener};

pub static DISCOVERY_MANAGER: Lazy<DiscoveryManager> = Lazy::new(DiscoveryManager::new);

#[tauri::command]
fn greet(name: &str) -> String {
    format!("Hello, {}! You've been greeted from Rust!", name)
}

#[tauri::command]
fn get_pairing_qr(identity: tauri::State<'_, auth::IdentityManager>) -> Result<String, String> {
    identity.generate_pairing_qr().map_err(|e| e.to_string())
}

#[tauri::command]
async fn get_trusted_devices(
    db: tauri::State<'_, db::DbManager>,
) -> Result<Vec<db::TrustedDevice>, String> {
    db.list_trusted_devices().await.map_err(|e| e.to_string())
}

#[tauri::command]
async fn remove_trusted_device(
    id: String,
    db: tauri::State<'_, db::DbManager>,
) -> Result<(), String> {
    db.remove_trusted_device(&id)
        .await
        .map_err(|e| e.to_string())
}

#[tauri::command]
async fn get_clipboard_history(
    limit: i64,
    db: tauri::State<'_, db::DbManager>,
) -> Result<Vec<db::ClipboardEntry>, String> {
    db.list_clipboard_history(limit).await.map_err(|e| e.to_string())
}

#[derive(serde::Serialize)]
struct DeviceInfo {
    id: String,
    name: String,
}

#[tauri::command]
fn get_my_device_info(
    identity: tauri::State<'_, auth::IdentityManager>,
) -> Result<DeviceInfo, String> {
    Ok(DeviceInfo {
        id: identity.get_device_id().to_string(),
        name: identity.get_device_name().to_string(),
    })
}

#[tauri::command]
fn reinject_clipboard_entry(
    content: String,
    hash: String,
    mime: String,
    clipboard: tauri::State<'_, Arc<ClipboardManager>>,
) -> Result<(), String> {
    clipboard.inject_clipboard(content, hash, &mime).map_err(|e| e.to_string())
}

#[cfg_attr(mobile, tauri::mobile_entry_point)]
pub fn run() {
    if let Err(e) = tauri::Builder::default()
        .plugin(tauri_plugin_notification::init())
        .plugin(tauri_plugin_autostart::Builder::new().build())
        .plugin(tauri_plugin_opener::init())
        .setup(|app| {
            // ... (keep identity, db, network setup as is)
            let app_data_dir = app.path().app_data_dir().expect("Failed to get app data dir");

            let identity_manager = auth::IdentityManager::load_or_create(app_data_dir.clone()).expect("Failed to initialize identity");
            let db_manager = tauri::async_runtime::block_on(async { db::DbManager::init(app_data_dir).await.expect("Failed to initialize database") });
            app.manage(identity_manager);
            app.manage(db_manager);
            app.manage(network::NetState::new());

            let app_handle = app.handle().clone();
            let app_handle_bt = app_handle.clone();
            tauri::async_runtime::spawn(async move { network::start_tcp_listener(app_handle).await.ok(); });
            std::thread::spawn(move || { network_bt::start_bluetooth_listener(app_handle_bt).ok(); });

            let identity = app.state::<auth::IdentityManager>();
            DISCOVERY_MANAGER.start(identity.get_device_id().to_string(), identity.get_device_name().to_string(), 12716);
            
            let clipboard_manager = Arc::new(ClipboardManager::new(app.handle().clone()));
            app.manage(clipboard_manager.clone());
            let cm = clipboard_manager.clone();
            std::thread::spawn(move || { cm.start_listener(); });

            // --- Setup System Tray ---
            use tauri::menu::{Menu, MenuItem};
            use tauri::tray::TrayIconBuilder;
            let quit_i = MenuItem::with_id(app, "quit", "Quit LinkSync", true, None::<&str>)?;
            let show_i = MenuItem::with_id(app, "show", "Show Dashboard", true, None::<&str>)?;
            let sync_i = MenuItem::with_id(app, "sync", "Sync Clipboard 🚀", true, None::<&str>)?;
            let menu = Menu::with_items(app, &[&show_i, &sync_i, &quit_i])?;

            let _tray = TrayIconBuilder::new()
                .icon(app.default_window_icon().unwrap().clone())
                .menu(&menu)
                .show_menu_on_left_click(true)
                .on_menu_event(|app, event| {
                    let id = &event.id;
                    println!("[TRAY] ⚡ Tray event received: {:?}", id);
                    if id == "quit" {
                        app.exit(0);
                    } else if id == "show" {
                        if let Some(window) = app.get_webview_window("main") {
                            window.show().ok();
                            window.set_focus().ok();
                        }
                    } else if id == "sync" {
                        println!("[TRAY] 🔔 SYNC BUTTON CLICKED");
                        let cm = app.state::<Arc<ClipboardManager>>();
                        cm.check_clipboard_manual();
                    }
                })
                .build(app)?;

            // Dashboard-to-Broadcast event listener is now handled directly in clipboard.rs
            // to ensure single-source-of-truth broadcasting and more robust error handling.

            Ok(())
        })
        .on_window_event(|window, event| match event {
            tauri::WindowEvent::CloseRequested { api, .. } => {
                api.prevent_close();
                window.hide().ok();
            }
            _ => {}
        })
        .invoke_handler(tauri::generate_handler![
            greet,
            get_pairing_qr,
            get_trusted_devices,
            remove_trusted_device,
            get_my_device_info,
            get_clipboard_history,
            network::get_session_status,
            network::broadcast_clipboard_update,
            reinject_clipboard_entry
        ])
        .run(tauri::generate_context!())
    {
        eprintln!("Error while running Tauri application: {:?}", e);
    }
}
