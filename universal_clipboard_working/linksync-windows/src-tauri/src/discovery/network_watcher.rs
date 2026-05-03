use windows::Networking::Connectivity::{NetworkInformation, NetworkStatusChangedEventHandler};
use std::sync::Arc;
use tokio::sync::mpsc;

/// Watcher that listens for Windows network change events.
pub struct NetworkWatcher {
    _registration_token: windows::Foundation::EventRegistrationToken,
}

impl NetworkWatcher {
    /// Creates a new NetworkWatcher that sends a signal on the given channel whenever the network changes.
    pub fn new(tx: mpsc::Sender<()>) -> anyhow::Result<Self> {
        let tx = Arc::new(tx);
        
        let handler = NetworkStatusChangedEventHandler::new(move |_| {
            let tx = tx.clone();
            // Network change detected!
            println!("[NETWORK-WATCHER] Network status changed detected by Windows.");
            
            // We spawn a small task to send the signal to avoid blocking the WinRT thread
            tauri::async_runtime::spawn(async move {
                // Debounce: Wait a bit for the new IP to stabilize (DHCP can take a second)
                tokio::time::sleep(std::time::Duration::from_secs(2)).await;
                let _ = tx.send(()).await;
            });
            
            Ok(())
        });

        let token = NetworkInformation::NetworkStatusChanged(&handler)?;
        
        Ok(Self {
            _registration_token: token,
        })
    }
}
