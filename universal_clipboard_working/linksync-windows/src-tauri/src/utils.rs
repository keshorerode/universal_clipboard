/// Shared utility functions used across multiple modules.

/// Detects the local network IP address by connecting to a public DNS server.
/// This doesn't actually send data — it just determines which interface would be used.
pub fn get_local_ip() -> Option<String> {
    let socket = std::net::UdpSocket::bind("0.0.0.0:0").ok()?;
    socket.connect("8.8.8.8:80").ok()?;
    let addr = socket.local_addr().ok()?;
    Some(addr.ip().to_string())
}

/// Async version of get_local_ip for use in async contexts.
pub async fn get_local_ip_async() -> Option<String> {
    tokio::task::spawn_blocking(get_local_ip_sync)
        .await
        .ok()
        .flatten()
}

/// Sync version (same as get_local_ip, named explicitly for clarity).
fn get_local_ip_sync() -> Option<String> {
    get_local_ip()
}

/// Retrieves the local Bluetooth adapter's MAC address via WMIC (more robust than WinRT in some contexts).
pub async fn get_local_bt_mac() -> Option<String> {
    tokio::task::spawn_blocking(|| {
        use std::process::Command;
        
        let output = Command::new("wmic")
            .args(&["path", "Win32_NetworkAdapter", "where", "AdapterTypeId=0 and Name like '%Bluetooth%'", "get", "MACAddress"])
            .output()
            .ok()?;
            
        let stdout = String::from_utf8_lossy(&output.stdout);
        
        // Parse the output (format: MACAddress\nXX:XX:XX:XX:XX:XX\n)
        for line in stdout.lines() {
            let line = line.trim();
            if line.is_empty() || line.starts_with("MACAddress") {
                continue;
            }
            return Some(line.to_string());
        }
        None
    }).await.ok().flatten()
}
