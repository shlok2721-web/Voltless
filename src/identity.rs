//! Persistent device identity, independent of Bluetooth or Wi-Fi.
//!
//! Every Voltless installation (this laptop, each phone) gets a random UUID
//! the first time it runs. That UUID -- never a Bluetooth MAC, an SSID, or
//! an IP address -- is the primary identity used to recognize "the
//! registered device" across restarts, hotspot switches and DHCP lease
//! changes. MACs/SSIDs/IPs all come and go (randomized MACs, roaming,
//! re-leased addresses); the device ID does not.
//!
//! Storage is a couple of small JSON files under `$XDG_CONFIG_HOME/voltless`
//! (falling back to `~/.config/voltless`), not the Secret Service keyring
//! `keyring.rs` uses for the Bluetooth MAC: identity must be readable even
//! when no keyring daemon is running (e.g. very early in a session), and
//! none of it is secret -- a device ID is an identifier, not a credential.

use anyhow::{Context, Result};
use serde::{Deserialize, Serialize};
use std::collections::HashMap;
use std::path::PathBuf;
use std::time::{SystemTime, UNIX_EPOCH};
use uuid::Uuid;

/// This installation's own identity.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SelfIdentity {
    pub device_id: Uuid,
}

/// What we remember about the one registered peer (the phone), keyed by its
/// persistent device ID so it survives MAC randomization, SSID changes and
/// new DHCP leases alike.
#[derive(Debug, Clone, Default, Serialize, Deserialize)]
pub struct KnownDevice {
    pub device_id: Uuid,
    pub name: String,
    /// Transports this device has been seen to support, e.g. `["wifi",
    /// "bluetooth"]`. Purely informational/diagnostic.
    #[serde(default)]
    pub transports: Vec<String>,
    /// Last Wi-Fi network (SSID) we successfully reached it on, if known.
    /// Never trusted on its own -- see `wifi::matches_registered_hotspot`
    /// and the reachability check that always precedes actually using it.
    #[serde(default)]
    pub last_ssid: Option<String>,
    /// Last ip:port we successfully reached it on. Only ever used as a
    /// first guess to try before falling back to full mDNS discovery; a
    /// stale entry just means that first guess fails and discovery runs.
    #[serde(default)]
    pub last_endpoint: Option<String>,
    /// The device's own Bluetooth address, if it has one and told us during
    /// a `Hello` handshake. Lets a device first registered purely over
    /// Wi-Fi still be reached over Bluetooth (Priority 2 fallback) without a
    /// separate pairing step purely to learn its address.
    #[serde(default)]
    pub bt_address: Option<String>,
    #[serde(default)]
    pub last_seen_unix: u64,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
struct Registry {
    devices: HashMap<Uuid, KnownDevice>,
}

pub(crate) fn config_dir() -> PathBuf {
    if let Some(xdg) = std::env::var_os("XDG_CONFIG_HOME") {
        return PathBuf::from(xdg).join("voltless");
    }
    std::env::var_os("HOME")
        .map(|h| PathBuf::from(h).join(".config").join("voltless"))
        .unwrap_or_else(|| PathBuf::from(".voltless"))
}

fn identity_path() -> PathBuf {
    config_dir().join("identity.json")
}

fn registry_path() -> PathBuf {
    config_dir().join("known_devices.json")
}

fn now_unix() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0)
}

/// Loads this machine's persistent device ID, generating and saving a new
/// one the first time Voltless runs here. Stable across restarts, hotspot
/// joins/leaves, IP and SSID changes -- nothing about the network is ever
/// part of this value.
pub fn load_or_create_self() -> Result<SelfIdentity> {
    let path = identity_path();
    if let Ok(bytes) = std::fs::read(&path) {
        if let Ok(id) = serde_json::from_slice::<SelfIdentity>(&bytes) {
            return Ok(id);
        }
    }
    let id = SelfIdentity {
        device_id: Uuid::new_v4(),
    };
    std::fs::create_dir_all(config_dir()).context("failed to create Voltless config directory")?;
    std::fs::write(&path, serde_json::to_vec_pretty(&id)?)
        .context("failed to persist this device's identity")?;
    Ok(id)
}

fn load_registry() -> Registry {
    std::fs::read(registry_path())
        .ok()
        .and_then(|bytes| serde_json::from_slice(&bytes).ok())
        .unwrap_or_default()
}

fn save_registry(reg: &Registry) -> Result<()> {
    std::fs::create_dir_all(config_dir())?;
    std::fs::write(registry_path(), serde_json::to_vec_pretty(reg)?)?;
    Ok(())
}

/// Looks up what we remember about `device_id`, if anything.
pub fn lookup(device_id: Uuid) -> Option<KnownDevice> {
    load_registry().devices.get(&device_id).cloned()
}

/// The single registered device, if exactly one is known. Mirrors the
/// Bluetooth bootstrap's "exactly one bonded device" heuristic, but scoped
/// to devices actually known to this registry (i.e. devices that have
/// completed a Voltless handshake over *some* transport) rather than every
/// bonded Bluetooth peripheral -- which is what let an unrelated Bluetooth
/// speaker get auto-registered before. See `bluetooth.rs` for the matching
/// fix on the Bluetooth bootstrap path itself.
pub fn only_known_device() -> Option<KnownDevice> {
    let reg = load_registry();
    let mut it = reg.devices.values();
    let first = it.next()?;
    if it.next().is_some() {
        return None;
    }
    Some(first.clone())
}

/// Records (or updates) what we know about a device we just successfully
/// talked to: its name, which transport that was over, and -- for Wi-Fi --
/// the network/endpoint that worked, so next time can skip straight to a
/// fast reachability check before falling back to full discovery.
pub fn remember(
    device_id: Uuid,
    name: &str,
    transport: &str,
    ssid: Option<&str>,
    endpoint: Option<&str>,
    bt_address: Option<&str>,
) -> Result<()> {
    let mut reg = load_registry();
    let entry = reg.devices.entry(device_id).or_insert_with(|| KnownDevice {
        device_id,
        ..Default::default()
    });
    entry.name = name.to_string();
    if !entry.transports.iter().any(|t| t == transport) {
        entry.transports.push(transport.to_string());
    }
    if let Some(ssid) = ssid {
        entry.last_ssid = Some(ssid.to_string());
    }
    if let Some(endpoint) = endpoint {
        entry.last_endpoint = Some(endpoint.to_string());
    }
    if let Some(bt_address) = bt_address {
        entry.bt_address = Some(bt_address.to_string());
    }
    entry.last_seen_unix = now_unix();
    save_registry(&reg)
}

/// Stores the Bluetooth address a known device was reached on (or dialled us
/// from). Unlike the keyring entry this needs no Secret Service daemon, so the
/// clipboard channel can always find the phone. No-op for an unknown device or
/// an unchanged address.
pub fn set_bt_address(device_id: Uuid, bt_address: &str) -> Result<()> {
    let mut reg = load_registry();
    if let Some(entry) = reg.devices.get_mut(&device_id) {
        if entry.bt_address.as_deref() != Some(bt_address) {
            entry.bt_address = Some(bt_address.to_string());
            save_registry(&reg)?;
        }
    }
    Ok(())
}

/// Forgets every known device (mirrors `keyring::forget_device`, called
/// together with it).
pub fn forget_all() -> Result<()> {
    save_registry(&Registry::default())
}

/// Drops every remembered device except `keep`. Used when a Bluetooth-bonded
/// phone shows up with a new persistent ID (reinstalled app, cleared data):
/// the old entry is stale and would otherwise make `only_known_device`
/// ambiguous forever.
pub fn keep_only(keep: Uuid) -> Result<()> {
    let mut reg = load_registry();
    let before = reg.devices.len();
    reg.devices.retain(|id, _| *id == keep);
    if reg.devices.len() != before {
        save_registry(&reg)?;
    }
    Ok(())
}
