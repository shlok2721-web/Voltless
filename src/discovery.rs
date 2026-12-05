//! mDNS/DNS-SD discovery of the Wi-Fi control service, so the laptop and the
//! phone can find each other's address and port on the local network
//! without ever hardcoding an IP (DHCP can and does change it) and without
//! Bluetooth.
//!
//! This is the Linux side of the pairing; the Android app advertises and
//! browses the identical service type via `NsdManager` (see
//! `wifi/WifiDiscovery.kt`). Every advertisement's TXT record carries the
//! advertiser's persistent device ID (`identity.rs`) -- the thing actually
//! used to recognize "the registered device", never the SSID, IP or port,
//! which only say how to reach it *right now*.
//!
//! Note on build risk: like `bluetooth.rs`, this file has been written to
//! the documented shape of its crate (`mdns-sd` 0.11) but has not been
//! compiled against it. If `cargo build` reports a mismatch, this is the
//! first place to look.

use anyhow::{Context, Result};
use mdns_sd::{ServiceDaemon, ServiceEvent, ServiceInfo};
use std::collections::HashMap;
use std::net::IpAddr;
use std::time::Duration;
use uuid::Uuid;

/// Service type both sides advertise/browse. Keep in lock-step with
/// Android's `WifiDiscovery.SERVICE_TYPE`.
pub const SERVICE_TYPE: &str = "_voltless-ctrl._tcp.local.";

/// TXT record key carrying the advertiser's persistent device ID.
const TXT_ID: &str = "id";
/// TXT record key carrying a human-readable device name.
const TXT_NAME: &str = "name";
/// TXT record key carrying a comma-separated transport list, purely
/// informational (diagnostics / future use).
const TXT_TRANSPORTS: &str = "transports";

/// Keeps the mDNS responder alive and the advertisement registered for as
/// long as this is held. Dropping it unregisters the service.
pub struct Advertiser {
    daemon: ServiceDaemon,
    fullname: String,
}

impl Advertiser {
    /// Advertises this laptop's Wi-Fi control service: a TCP listener on
    /// `port`, identified by `device_id`.
    pub fn start(device_id: Uuid, device_name: &str, port: u16) -> Result<Self> {
        let daemon = ServiceDaemon::new().context("failed to start the mDNS responder")?;

        let host_name = format!(
            "voltless-{}.local.",
            device_id
                .simple()
                .to_string()
                .chars()
                .take(8)
                .collect::<String>()
        );
        let instance_name = device_name.to_string();

        let mut properties = HashMap::new();
        properties.insert(TXT_ID.to_string(), device_id.to_string());
        properties.insert(TXT_NAME.to_string(), device_name.to_string());
        properties.insert(TXT_TRANSPORTS.to_string(), "wifi".to_string());

        // "" as the host IP tells mdns-sd to enumerate this machine's own
        // interface addresses itself, which is what we want: we never
        // hardcode an address here, and it stays correct across DHCP
        // renewals and hotspot joins because each new advertisement call
        // re-enumerates.
        let service_info = ServiceInfo::new(
            SERVICE_TYPE,
            &instance_name,
            &host_name,
            "",
            port,
            Some(properties),
        )
        .context("failed to build the mDNS service record")?
        .enable_addr_auto();

        let fullname = service_info.get_fullname().to_string();
        daemon
            .register(service_info)
            .context("failed to register the mDNS advertisement")?;

        Ok(Self { daemon, fullname })
    }
}

impl Drop for Advertiser {
    fn drop(&mut self) {
        let _ = self.daemon.unregister(&self.fullname);
        let _ = self.daemon.shutdown();
    }
}

/// A peer discovered on the local network.
#[derive(Debug, Clone)]
pub struct DiscoveredPeer {
    pub device_id: Option<Uuid>,
    pub name: String,
    pub addrs: Vec<IpAddr>,
    pub port: u16,
}

impl DiscoveredPeer {
    /// First address worth dialling, preferring IPv4 (simpler NAT/hotspot
    /// behavior in practice on both Android hotspots and home routers).
    pub fn best_addr(&self) -> Option<IpAddr> {
        self.addrs
            .iter()
            .find(|a| a.is_ipv4())
            .or_else(|| self.addrs.first())
            .copied()
    }
}

/// Browses for every Wi-Fi control service currently visible on the local
/// network for up to `timeout`. Used both for "is my registered phone
/// actually here right now" (filter the result by device ID) and for the
/// one-time bootstrap case where no device is registered yet.
pub async fn discover(timeout: Duration) -> Result<Vec<DiscoveredPeer>> {
    discover_until(timeout, None).await
}

/// Like [`discover`], but returns as soon as a peer with device ID `want` has
/// been resolved instead of always waiting out the full `timeout`.
async fn discover_until(timeout: Duration, want: Option<Uuid>) -> Result<Vec<DiscoveredPeer>> {
    let daemon = ServiceDaemon::new().context("failed to start the mDNS browser")?;
    let receiver = daemon
        .browse(SERVICE_TYPE)
        .context("failed to browse for the Wi-Fi control service")?;

    let mut found: HashMap<String, DiscoveredPeer> = HashMap::new();
    let deadline = tokio::time::Instant::now() + timeout;
    loop {
        let remaining = deadline.saturating_duration_since(tokio::time::Instant::now());
        if remaining.is_zero() {
            break;
        }
        let event = tokio::task::spawn_blocking({
            let receiver = receiver.clone();
            move || receiver.recv_timeout(remaining)
        })
        .await
        .context("mDNS browse task panicked")?;

        match event {
            Ok(ServiceEvent::ServiceResolved(info)) => {
                let device_id = info
                    .get_property_val_str(TXT_ID)
                    .and_then(|s| Uuid::parse_str(s).ok());
                let name = info
                    .get_property_val_str(TXT_NAME)
                    .unwrap_or_else(|| info.get_fullname())
                    .to_string();
                let addrs: Vec<IpAddr> = info.get_addresses().iter().copied().collect();
                let peer = DiscoveredPeer {
                    device_id,
                    name,
                    addrs,
                    port: info.get_port(),
                };
                let is_wanted = want.is_some() && peer.device_id == want && !peer.addrs.is_empty();
                found.insert(info.get_fullname().to_string(), peer);
                if is_wanted {
                    break;
                }
            }
            Ok(_) => {}
            Err(_) => break, // timed out on this iteration's recv
        }
    }

    let _ = daemon.stop_browse(SERVICE_TYPE);
    let _ = daemon.shutdown();
    Ok(found.into_values().collect())
}

/// Browses until a peer with this exact `device_id` shows up, or `timeout`
/// elapses. This -- never a cached SSID/IP -- is how we confirm "yes, the
/// registered device is actually reachable right now".
pub async fn find_device(device_id: Uuid, timeout: Duration) -> Result<Option<DiscoveredPeer>> {
    let peers = discover_until(timeout, Some(device_id)).await?;
    Ok(peers.into_iter().find(|p| p.device_id == Some(device_id)))
}
