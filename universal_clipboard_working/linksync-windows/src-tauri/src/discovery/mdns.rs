use mdns_sd::{ServiceDaemon, ServiceInfo};
use std::collections::HashMap;
use std::sync::Arc;
use tokio::sync::Notify;

// BUG-L3 FIX: Use shared utils module instead of duplicating get_local_ip

/// Starts the mDNS broadcaster for LinkSync.
///
/// Advertises `_linksync._tcp.local` on the given port.
/// TXT records include device metadata for discovery.
pub async fn start_broadcaster(
    mdns: ServiceDaemon,
    device_id: String,
    device_name: String,
    port: u16,
    stop_notify: Arc<Notify>,
) -> anyhow::Result<()> {
    // Create service info
    let service_type = "_linksync._tcp.local.";
    // BUG-W1 FIX: Use hyphen instead of period for instance name to avoid multi-label issues in some mDNS implementations
    let instance_name = format!("{}-{}", device_name, device_id);
    let host_name = format!("{}.local.", device_id);

    println!("[mDNS] Resolving local IP...");
    let resolved_ip = match crate::utils::get_local_ip_async().await {
        Some(ip) => {
            println!(
                "[mDNS] Detected IP: {}. Starting broadcaster for {} type {}",
                ip, instance_name, service_type
            );
            ip
        }
        None => {
            eprintln!("[mDNS] WARNING — Could not detect local IP. Letting mdns-sd auto-detect.");
            String::new()
        }
    };

    let current_os = std::env::consts::OS.to_string();

    let mut properties = HashMap::new();
    properties.insert("id".to_string(), device_id);
    properties.insert("name".to_string(), device_name);
    properties.insert("os".to_string(), current_os);
    properties.insert("version".to_string(), "1.0".to_string());
    if !resolved_ip.is_empty() {
        properties.insert("ip".to_string(), resolved_ip.clone());
    }

    println!("[mDNS] Creating ServiceInfo for {} on port {}...", instance_name, port);
    let my_service = ServiceInfo::new(
        service_type,
        &instance_name,
        &host_name,
        &resolved_ip,
        port,
        Some(properties),
    )?;

    let full_service_name = my_service.get_fullname().to_string();

    // Register the service
    println!("[mDNS] Registering service: {}...", full_service_name);
    mdns.register(my_service)?;
    println!("[mDNS] Service registered successfully!");

    // Wait for stop signal
    stop_notify.notified().await;

    // Unregister using the full service name
    println!("[mDNS] Unregistering service: {}...", full_service_name);
    mdns.unregister(&full_service_name)?;
    println!("[mDNS] Broadcaster stopped.");

    Ok(())
}
