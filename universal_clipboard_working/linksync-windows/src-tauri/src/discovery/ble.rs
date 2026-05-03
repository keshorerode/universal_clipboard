use btleplug::api::{Central, Manager as _, Peripheral as _, ScanFilter};
use btleplug::platform::Manager;
use std::collections::HashSet;
use std::sync::Arc;
use std::time::Duration;
use tokio::sync::Notify;
use tokio::time;
use uuid::Uuid;

/// Starts the BLE Scanner for LinkSync using the cross-platform `btleplug` crate.
///
/// This implements the "Flipped BLE Architecture". The PC acts as the Central (Scanner)
/// and actively looks for the Android device functioning as the Peripheral (Broadcaster).
/// It looks for the specific LinkSync Service UUID.
pub async fn start_scanner(stop_notify: Arc<Notify>) -> anyhow::Result<()> {
    let manager = Manager::new().await?;
    let adapters = manager.adapters().await?;

    if adapters.is_empty() {
        return Err(anyhow::anyhow!(
            "No Bluetooth adapters found on this system"
        ));
    }

    // Use the first available Bluetooth adapter
    let central = &adapters[0];

    let linksync_uuid = Uuid::parse_str("a1b2c3d4-e5f6-7890-abcd-119500c50c00")?;

    println!("BLE Scanner starting. Looking for LinkSync Android Peripheral...");

    // IMPORTANT: Use an empty ScanFilter (no UUID filter).
    // On Windows, btleplug's WinRT backend often does NOT expose advertised
    // service UUIDs in the scan results. Instead we scan for everything and
    // manually check service_data keys for our LinkSync UUID.
    central.start_scan(ScanFilter::default()).await?;
    println!("BLE Scanner: scan started (unfiltered mode for Windows compatibility)");

    let mut interval = time::interval(Duration::from_secs(2));
    let mut seen_devices: HashSet<String> = HashSet::new();
    let mut last_cleared = time::Instant::now();

    loop {
        tokio::select! {
            _ = interval.tick() => {
                // 🐛 BUG-05 FIX: Prevent Linear Memory Leak from MAC Address Randomization
                // Clear the deduplication set every 60 seconds to evict old ephemeral MACs
                if last_cleared.elapsed() > Duration::from_secs(60) {
                    seen_devices.clear();
                    last_cleared = time::Instant::now();
                }

                // Poll the discovered peripherals (tolerate transient errors)
                let peripherals = match central.peripherals().await {
                    Ok(p) => p,
                    Err(e) => {
                        eprintln!("BLE Scanner: transient error polling peripherals: {}", e);
                        continue;
                    }
                };

                for peripheral in peripherals {
                    let properties = match peripheral.properties().await {
                        Ok(p) => p,
                        Err(e) => {
                            eprintln!("BLE Scanner: transient error reading peripheral properties: {}", e);
                            continue;
                        }
                    };
                    if let Some(props) = properties {
                        // Check TWO ways to identify a LinkSync device:
                        // 1. Service UUID in the services list (works on Linux/BlueZ)
                        // 2. Service data key matching our UUID (works on Windows/WinRT)
                        let has_service_uuid = props.services.contains(&linksync_uuid);
                        let has_service_data = props.service_data.contains_key(&linksync_uuid);

                        // 🐛 BUG-06 FIX: Mitigation for high tick-rate on unfiltered scans
                        // Windows btleplug requires ScanFilter::default(), so we see EVERYTHING.
                        // We must return early here if it's not our device before parsing.
                        if !has_service_uuid && !has_service_data {
                            continue;
                        }

                        // Deduplicate: only report each device once per 60s window
                        let peripheral_id = peripheral.id().to_string();
                        if seen_devices.contains(&peripheral_id) {
                            continue;
                        }
                        seen_devices.insert(peripheral_id.clone());

                            let name = props.local_name.unwrap_or_else(|| "Unknown Android".to_string());

                            // Extract Device ID from service data (LinkSync UUID key)
                            let device_id = if let Some(data) = props.service_data.get(&linksync_uuid) {
                                String::from_utf8_lossy(data).to_string()
                            } else {
                                "Unknown_ID".to_string()
                            };

                            let match_source = if has_service_uuid && has_service_data {
                                "UUID+ServiceData"
                            } else if has_service_uuid {
                                "UUID"
                            } else {
                                "ServiceData"
                            };

                            println!("📶 BLE Scanner found Android Device: {} (id={}, matched via {}, peripheral={})",
                                name, device_id, match_source, peripheral_id);

                            // TODO (Phase 2): Fire Tauri Event to React UI here or pass to the DB
                    }
                }
            }
            _ = stop_notify.notified() => {
                println!("BLE Scanner stop signal received.");
                break;
            }
        }
    }

    // Clean up
    central.stop_scan().await?;
    println!("BLE Scanner stopped.");

    Ok(())
}
