pub mod ble;
pub mod mdns;
pub mod network_watcher;

use mdns_sd::ServiceDaemon;
use std::sync::{Arc, Mutex};
use tokio::sync::{Notify, mpsc};

/// Discovery Manager to coordinate mDNS broadcasting and BLE scanning.
pub struct DiscoveryManager {
    stop_notify: Arc<Notify>,
    params: Mutex<Option<(String, String, u16)>>,
    mdns_daemon: ServiceDaemon,
}

impl DiscoveryManager {
    pub fn new() -> Self {
        let manager = Self {
            stop_notify: Arc::new(Notify::new()),
            params: Mutex::new(None),
            mdns_daemon: ServiceDaemon::new().expect("Failed to initialize mDNS daemon"),
        };

        manager
    }

    /// Starts mDNS broadcaster and BLE scanner in the background.
    pub fn start(&self, device_id: String, device_name: String, port: u16) {
        // Store params for automatic refresh
        {
            let mut p = self.params.lock().unwrap();
            if p.is_none() {
                // First time starting: set up the network watcher
                self.setup_network_watcher();
            }
            *p = Some((device_id.clone(), device_name.clone(), port));
        }

        let stop_mdns = self.stop_notify.clone();
        let mdns_id = device_id.clone();
        let mdns_name = device_name.clone();
        let mdns_daemon = self.mdns_daemon.clone();

        println!("[DISCOVERY] Starting broadcasters for {} (ID: {}) on port {}", mdns_name, mdns_id, port);

        // Start mDNS Broadcaster
        tauri::async_runtime::spawn(async move {
            if let Err(e) = mdns::start_broadcaster(mdns_daemon, mdns_id, mdns_name, port, stop_mdns).await {
                eprintln!("mDNS Broadcaster error: {}", e);
            }
        });

        let stop_ble = self.stop_notify.clone();

        // Start BLE Scanner (Flipped Architecture: PC scans, Android broadcasts)
        tauri::async_runtime::spawn(async move {
            if let Err(e) = ble::start_scanner(stop_ble).await {
                eprintln!("BLE Scanner error: {}", e);
            }
        });
    }

    fn setup_network_watcher(&self) {
        let (tx, mut rx) = mpsc::channel(1);
        
        // Start the OS-level watcher
        if let Err(e) = network_watcher::NetworkWatcher::new(tx) {
            eprintln!("[DISCOVERY] Failed to start NetworkWatcher: {}", e);
            return;
        }

        // Background task to handle refresh signals
        tauri::async_runtime::spawn(async move {
            while let Some(_) = rx.recv().await {
                println!("[DISCOVERY] Network change detected. Refreshing broadcasters...");
                
                // Get the current params from the static manager
                let params = {
                     let p = crate::DISCOVERY_MANAGER.params.lock().unwrap();
                     p.clone()
                };

                if let Some((id, name, port)) = params {
                    // 1. Stop existing broadcasters
                    crate::DISCOVERY_MANAGER.stop();
                    
                    // 2. Wait a moment for cleanup
                    tokio::time::sleep(std::time::Duration::from_millis(500)).await;
                    
                    // 3. Restart with same params (mDNS will pick up the NEW local IP)
                    crate::DISCOVERY_MANAGER.start(id, name, port);
                    println!("[DISCOVERY] Broadcasters refreshed successfully.");
                } else {
                    println!("[DISCOVERY] No active params found, skipping refresh.");
                }
            }
        });
    }

    pub fn stop(&self) {
        self.stop_notify.notify_waiters();
    }
}
