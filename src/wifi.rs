//! All Wi-Fi management goes through `nmcli` subprocess calls, per the
//! agreed trade-off: this is far less code than binding NetworkManager's
//! D-Bus connection-settings API for what's a handful of narrow operations.

use anyhow::{anyhow, Result};
use std::net::IpAddr;
use tokio::process::Command;

/// Returns the IPv4 address of the first non-loopback "connected" device, if
/// any. Used for the fast path: if we're already network-reachable, skip the
/// hotspot dance entirely.
pub async fn current_default_iface_ip() -> Result<Option<IpAddr>> {
    let out = Command::new("nmcli")
        .args(["-t", "-f", "DEVICE,STATE,TYPE", "device"])
        .output()
        .await?;
    let text = String::from_utf8_lossy(&out.stdout);

    for line in text.lines() {
        let parts: Vec<&str> = line.split(':').collect();
        if parts.len() >= 3 && parts[1] == "connected" && parts[2] != "loopback" {
            if let Some(ip) = device_ipv4(parts[0]).await? {
                return Ok(Some(ip));
            }
        }
    }
    Ok(None)
}

async fn device_ipv4(device: &str) -> Result<Option<IpAddr>> {
    let out = Command::new("nmcli")
        .args(["-t", "-f", "IP4.ADDRESS", "device", "show", device])
        .output()
        .await?;
    let text = String::from_utf8_lossy(&out.stdout);

    for line in text.lines() {
        if let Some(rest) = line.strip_prefix("IP4.ADDRESS[1]:") {
            let ip_str = rest.split('/').next().unwrap_or("");
            if let Ok(ip) = ip_str.parse::<IpAddr>() {
                return Ok(Some(ip));
            }
        }
    }
    Ok(None)
}

/// Name of whatever connection is currently active, so it can be restored
/// after a temporary hotspot join. `None` if nothing was active (matches
/// your current setup with no home Wi-Fi).
pub async fn snapshot_active_connection() -> Result<Option<String>> {
    let out = Command::new("nmcli")
        .args(["-t", "-f", "NAME,TYPE", "connection", "show", "--active"])
        .output()
        .await?;
    let text = String::from_utf8_lossy(&out.stdout);

    for line in text.lines() {
        let parts: Vec<&str> = line.split(':').collect();
        if parts.len() >= 2 && parts[1] != "loopback" {
            return Ok(Some(parts[0].to_string()));
        }
    }
    Ok(None)
}

pub async fn connect_to_hotspot(ssid: &str, password: &str) -> Result<()> {
    let status = Command::new("nmcli")
        .args(["device", "wifi", "connect", ssid, "password", password])
        .status()
        .await?;
    if !status.success() {
        return Err(anyhow!("nmcli failed to join hotspot '{ssid}'"));
    }
    Ok(())
}

/// Removes the temporary connection profile nmcli created for the hotspot
/// join (nmcli names it after the SSID by default).
pub async fn disconnect_hotspot(ssid: &str) -> Result<()> {
    let _ = Command::new("nmcli")
        .args(["connection", "delete", ssid])
        .status()
        .await;
    Ok(())
}

pub async fn restore_connection(name: &str) -> Result<()> {
    let _ = Command::new("nmcli")
        .args(["connection", "up", name])
        .status()
        .await;
    Ok(())
}
