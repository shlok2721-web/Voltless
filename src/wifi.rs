//! All Wi-Fi management goes through `nmcli` (NetworkManager's CLI).
//!
//! Architecture reminder: in this application Android is ALWAYS the Wi-Fi
//! hotspot and Linux is ALWAYS the client. Nothing in this file ever starts
//! a Linux-side access point -- every function here either inspects the
//! current connection or joins an existing network Android is hosting.

use anyhow::{anyhow, Context, Result};
use std::net::{IpAddr, Ipv4Addr};
use std::time::Duration;
use tokio::process::Command;

/// A snapshot of "what is Linux's Wi-Fi doing right now", rich enough to
/// tell a merely-up connection apart from one that's actually the
/// registered Android hotspot.
#[derive(Debug, Clone, Default)]
pub struct WifiStatus {
    pub enabled: bool,
    pub iface: Option<String>,
    pub connection_name: Option<String>,
    pub ssid: Option<String>,
    pub bssid: Option<String>,
    pub ip: Option<IpAddr>,
    /// Prefix length of `ip` (the `24` in `192.168.1.5/24`).
    pub prefix: Option<u8>,
}

/// What to restore once a temporary hotspot join is torn down.
#[derive(Debug, Clone)]
pub struct NetworkSnapshot {
    pub radio_was_enabled: bool,
    pub previous_connection: Option<String>,
}

/// Splits one line of `nmcli -t` terse output on unescaped `:`. nmcli
/// backslash-escapes literal `:` characters that occur inside a field value
/// (notably inside a BSSID, which is itself colon-separated), so a naive
/// `line.split(':')` would shred a MAC address into six bogus fields.
fn split_terse(line: &str) -> Vec<String> {
    let mut fields = Vec::new();
    let mut current = String::new();
    let mut chars = line.chars();
    while let Some(c) = chars.next() {
        match c {
            '\\' => {
                if let Some(next) = chars.next() {
                    current.push(next);
                }
            }
            ':' => fields.push(std::mem::take(&mut current)),
            other => current.push(other),
        }
    }
    fields.push(current);
    fields
}

/// Whether NetworkManager reports the Wi-Fi radio as enabled.
pub async fn radio_enabled() -> Result<bool> {
    let out = Command::new("nmcli")
        .args(["-t", "-f", "WIFI", "radio"])
        .output()
        .await
        .context("failed to invoke nmcli")?;
    Ok(String::from_utf8_lossy(&out.stdout)
        .trim()
        .eq_ignore_ascii_case("enabled"))
}

/// Turns the Wi-Fi radio on and waits for NetworkManager to confirm it.
pub async fn enable_radio() -> Result<()> {
    // A soft rfkill block makes `nmcli radio wifi on` appear to succeed while
    // the radio stays down, so clear it first (harmless if rfkill is absent).
    let _ = Command::new("rfkill")
        .args(["unblock", "wifi"])
        .status()
        .await;
    let status = Command::new("nmcli")
        .args(["radio", "wifi", "on"])
        .status()
        .await
        .context("failed to invoke nmcli")?;
    if !status.success() {
        return Err(anyhow!("nmcli failed to enable the Wi-Fi radio"));
    }
    for _ in 0..20 {
        if radio_enabled().await.unwrap_or(false) {
            return Ok(());
        }
        tokio::time::sleep(Duration::from_millis(250)).await;
    }
    Err(anyhow!("Wi-Fi radio did not report enabled in time"))
}

/// Whether an nmcli device STATE column means "fully connected". Terse
/// `nmcli device` output prints the word (`connected`, possibly followed by
/// a qualifier such as `connected (externally)`), while `device show` prints
/// the numeric form (`100 (connected)`); accept both so a change of nmcli
/// output style cannot make a live connection look down.
fn is_connected_state(state: &str) -> bool {
    let state = state.trim();
    state.starts_with("connected") || state.starts_with("100")
}

/// First device nmcli reports as a connected Wi-Fi adapter, if any.
async fn connected_wifi_iface() -> Result<Option<String>> {
    let out = Command::new("nmcli")
        .args(["-t", "-f", "DEVICE,TYPE,STATE", "device"])
        .output()
        .await
        .context("failed to invoke nmcli")?;
    let text = String::from_utf8_lossy(&out.stdout);
    for line in text.lines() {
        let fields = split_terse(line);
        if fields.len() >= 3 && fields[1] == "wifi" && is_connected_state(&fields[2]) {
            return Ok(Some(fields[0].clone()));
        }
    }
    Ok(None)
}

/// Full picture of the current Wi-Fi connection: interface, NetworkManager
/// connection name, associated SSID/BSSID, and assigned IPv4 address.
/// Returns a mostly-empty [`WifiStatus`] (rather than erroring) whenever the
/// radio is off or nothing is connected, since both are routine states the
/// caller needs to branch on, not failures.
pub async fn current_status() -> Result<WifiStatus> {
    let enabled = radio_enabled().await.unwrap_or(false);
    if !enabled {
        return Ok(WifiStatus::default());
    }

    let Some(iface) = connected_wifi_iface().await? else {
        return Ok(WifiStatus {
            enabled: true,
            ..Default::default()
        });
    };

    let mut connection_name = None;
    let mut ip = None;
    let mut prefix = None;
    let out = Command::new("nmcli")
        .args([
            "-t",
            "-f",
            "GENERAL.CONNECTION,IP4.ADDRESS",
            "device",
            "show",
            &iface,
        ])
        .output()
        .await
        .context("failed to invoke nmcli")?;
    for line in String::from_utf8_lossy(&out.stdout).lines() {
        if let Some(rest) = line.strip_prefix("GENERAL.CONNECTION:") {
            if rest != "--" && !rest.is_empty() {
                connection_name = Some(rest.to_string());
            }
        } else if let Some(rest) = line.strip_prefix("IP4.ADDRESS[1]:") {
            let mut parts = rest.split('/');
            let ip_str = parts.next().unwrap_or("");
            ip = ip_str.parse::<IpAddr>().ok();
            prefix = parts.next().and_then(|p| p.trim().parse::<u8>().ok());
        }
    }

    let mut ssid = None;
    let mut bssid = None;
    let ap_out = Command::new("nmcli")
        .args([
            "-t",
            "-f",
            "ACTIVE,SSID,BSSID",
            "device",
            "wifi",
            "list",
            "ifname",
            &iface,
            // Read NetworkManager's cached scan results. Without this nmcli
            // may trigger a fresh scan on every status check, and a scan makes
            // the radio leave the connected channel (dropped packets, slow
            // mDNS/TCP) -- worst while Bluetooth is busy on the same chip.
            "--rescan",
            "no",
        ])
        .output()
        .await
        .context("failed to invoke nmcli")?;
    for line in String::from_utf8_lossy(&ap_out.stdout).lines() {
        let fields = split_terse(line);
        if fields.len() >= 3 && fields[0] == "yes" {
            ssid = Some(fields[1].clone());
            bssid = Some(fields[2].clone());
            break;
        }
    }

    Ok(WifiStatus {
        enabled: true,
        iface: Some(iface),
        connection_name,
        ssid,
        bssid,
        ip,
        prefix,
    })
}

/// Hint-only comparison: SSID/BSSID identify which network this is, they
/// are never treated as an authentication credential.
pub fn matches_registered_hotspot(
    status: &WifiStatus,
    registered_ssid: Option<&str>,
    registered_bssid: Option<&str>,
) -> bool {
    if let (Some(want), Some(have)) = (registered_bssid, status.bssid.as_deref()) {
        return want.eq_ignore_ascii_case(have);
    }
    if let (Some(want), Some(have)) = (registered_ssid, status.ssid.as_deref()) {
        return want == have;
    }
    false
}

/// Whether `other_ip` (an IPv4 literal) lies inside the subnet of this
/// machine's current Wi-Fi address. Used to detect that both ends are already
/// on the same network, in which case no hotspot join is needed.
pub fn shares_subnet(status: &WifiStatus, other_ip: &str) -> bool {
    let (Some(IpAddr::V4(mine)), Some(prefix)) = (status.ip, status.prefix) else {
        return false;
    };
    let Ok(other) = other_ip.parse::<Ipv4Addr>() else {
        return false;
    };
    if prefix == 0 || prefix > 32 {
        return false;
    }
    let mask = u32::MAX << (32 - u32::from(prefix));
    (u32::from(mine) & mask) == (u32::from(other) & mask)
}

/// Records enough of the current network state to restore it later.
pub async fn snapshot() -> Result<NetworkSnapshot> {
    Ok(NetworkSnapshot {
        radio_was_enabled: radio_enabled().await.unwrap_or(true),
        previous_connection: active_connection_name().await.unwrap_or(None),
    })
}

/// Name of the active Wi-Fi connection, if any. Only the Wi-Fi profile is
/// worth restoring: Ethernet, VPNs and the like are never touched by a
/// hotspot join, so reactivating them afterwards would be pointless (and could
/// even bounce a working wired link).
async fn active_connection_name() -> Result<Option<String>> {
    let out = Command::new("nmcli")
        .args(["-t", "-f", "NAME,TYPE", "connection", "show", "--active"])
        .output()
        .await
        .context("failed to invoke nmcli")?;
    for line in String::from_utf8_lossy(&out.stdout).lines() {
        let fields = split_terse(line);
        if fields.len() >= 2 && fields[1] == "802-11-wireless" {
            return Ok(Some(fields[0].clone()));
        }
    }
    Ok(None)
}

async fn connection_profile_exists(name: &str) -> Result<bool> {
    let out = Command::new("nmcli")
        .args(["-t", "-f", "NAME", "connection", "show"])
        .output()
        .await
        .context("failed to invoke nmcli")?;
    Ok(String::from_utf8_lossy(&out.stdout)
        .lines()
        .any(|l| l == name))
}

/// Joins the Android hotspot, returning `true` if nmcli had to create a
/// brand-new connection profile to do so (meaning it's ours to clean up
/// afterward) or `false` if it reused an existing, user-owned profile
/// (meaning we must leave it alone when we're done).
///
/// `password` is `None` (or empty) for an open network.
pub async fn connect_to_hotspot(ssid: &str, password: Option<&str>) -> Result<bool> {
    // Fail safe: if we can't tell whether the profile already existed,
    // assume it did, so a lookup failure never causes us to delete
    // something the user created.
    let existed_before = connection_profile_exists(ssid).await.unwrap_or(true);
    let password = password.filter(|p| !p.is_empty());
    // Scans run in the background from the very first moment, so the phone's
    // SSID shows up as early as the radio can see it.
    let _scan = ScanBurst::start();
    let iface = wifi_iface().await;
    let mut created = false;
    let mut round: u32 = 0;
    let deadline = tokio::time::Instant::now() + Duration::from_secs(40);
    let mut last_err = String::from("no attempt made");
    loop {
        if let Ok(st) = current_status().await {
            if st.ssid.as_deref() == Some(ssid) && st.ip.is_some() {
                return Ok(created);
            }
        }

        // 1. Explicit, SSID-addressed join: a profile for exactly this SSID,
        //    marked hidden so NetworkManager probes for the SSID directly
        //    instead of waiting for it to appear in a scan result.
        if !existed_before && !created {
            let mut add = Command::new("nmcli");
            add.args([
                "connection",
                "add",
                "type",
                "wifi",
                "con-name",
                ssid,
                "ssid",
                ssid,
                "802-11-wireless.hidden",
                "yes",
            ]);
            if let Some(iface) = &iface {
                add.args(["ifname", iface]);
            }
            if let Some(pw) = password {
                add.args(["wifi-sec.key-mgmt", "wpa-psk", "wifi-sec.psk", pw]);
            }
            match add.output().await {
                Ok(out) if out.status.success() => created = true,
                Ok(out) => last_err = String::from_utf8_lossy(&out.stderr).trim().to_string(),
                Err(e) => return Err(anyhow!("failed to invoke nmcli: {e}")),
            }
        }
        if created || existed_before {
            let mut up = Command::new("nmcli");
            up.args(["--wait", "12", "connection", "up", "id", ssid]);
            if let Some(iface) = &iface {
                up.args(["ifname", iface]);
            }
            up.kill_on_drop(true);
            match up.output().await {
                Ok(out) if out.status.success() => return Ok(created),
                Ok(out) => last_err = String::from_utf8_lossy(&out.stderr).trim().to_string(),
                Err(e) => return Err(anyhow!("failed to invoke nmcli: {e}")),
            }
        }

        // 2. Scan-based join (works for WPA3/other security the explicit
        //    profile above doesn't describe).
        let mut cmd = Command::new("nmcli");
        cmd.args(["--wait", "10", "device", "wifi", "connect", ssid]);
        if let Some(pw) = password {
            cmd.args(["password", pw]);
        }
        if let Some(iface) = &iface {
            cmd.args(["ifname", iface]);
        }
        cmd.kill_on_drop(true);
        match cmd.output().await {
            Ok(out) if out.status.success() => return Ok(created || !existed_before),
            Ok(out) => last_err = String::from_utf8_lossy(&out.stderr).trim().to_string(),
            Err(e) => return Err(anyhow!("failed to invoke nmcli: {e}")),
        }

        if tokio::time::Instant::now() >= deadline {
            if created {
                let _ = disconnect_hotspot(ssid).await;
            }
            return Err(anyhow!(
                "nmcli could not join hotspot '{ssid}' ({last_err})"
            ));
        }
        // Growing pause between whole join rounds (each already waited on
        // NetworkManager for up to ~12 s): 1.5 s, 2.5 s, 3.5 s ... capped at
        // 5 s. A fixed 800 ms made a not-yet-visible hotspot trigger several
        // nmcli commands per second.
        round += 1;
        let pause = (500 + 1000 * u64::from(round)).min(5000);
        tokio::time::sleep(Duration::from_millis(pause)).await;
    }
}

/// First Wi-Fi device NetworkManager knows about, connected or not.
async fn wifi_iface() -> Option<String> {
    let out = Command::new("nmcli")
        .args(["-t", "-f", "DEVICE,TYPE", "device"])
        .output()
        .await
        .ok()?;
    String::from_utf8_lossy(&out.stdout).lines().find_map(|l| {
        let f = split_terse(l);
        (f.len() >= 2 && f[1] == "wifi").then(|| f[0].clone())
    })
}

/// Repeated `nmcli device wifi rescan` in the background, started the instant
/// the phone says it is switching its hotspot on. Stops when dropped.
pub struct ScanBurst(tokio::task::JoinHandle<()>);

impl ScanBurst {
    pub fn start() -> Self {
        Self(tokio::spawn(async {
            // NetworkManager refuses a scan that follows another too closely
            // ("Scanning not allowed immediately following previous scan"), so
            // asking every 1.2 s mostly produced errors and constant radio
            // churn. One request now, a second shortly after (the phone's AP is
            // just coming up), then a relaxed rhythm for about a minute.
            for i in 0..14u32 {
                let _ = Command::new("nmcli")
                    .args(["device", "wifi", "rescan"])
                    .stderr(std::process::Stdio::null())
                    .stdout(std::process::Stdio::null())
                    .status()
                    .await;
                let pause = if i == 0 { 2500 } else { 4500 };
                tokio::time::sleep(Duration::from_millis(pause)).await;
            }
        }))
    }
}

impl Drop for ScanBurst {
    fn drop(&mut self) {
        self.0.abort();
    }
}

/// Polls [`current_status`] until it reports an IPv4 address or `timeout`
/// elapses.
pub async fn wait_until_connected(timeout: Duration) -> Result<WifiStatus> {
    let deadline = tokio::time::Instant::now() + timeout;
    loop {
        let status = current_status().await?;
        if status.ip.is_some() {
            return Ok(status);
        }
        if tokio::time::Instant::now() >= deadline {
            return Err(anyhow!(
                "timed out waiting for an IP address from the hotspot"
            ));
        }
        // Each status check runs several nmcli commands; once a second is
        // plenty to notice a fresh DHCP lease.
        tokio::time::sleep(Duration::from_millis(1000)).await;
    }
}

/// Removes the connection profile nmcli created for a temporary hotspot
/// join (nmcli names new profiles after the SSID). Only ever called for a
/// profile Voltless itself created -- see [`connect_to_hotspot`]'s return
/// value.
async fn disconnect_hotspot(ssid: &str) -> Result<()> {
    let _ = Command::new("nmcli")
        .args(["connection", "down", ssid])
        .status()
        .await;
    let _ = Command::new("nmcli")
        .args(["connection", "delete", ssid])
        .status()
        .await;
    Ok(())
}

async fn restore_connection(name: &str) -> Result<()> {
    let _ = Command::new("nmcli")
        .args(["connection", "up", name])
        .status()
        .await;
    Ok(())
}

/// Tears down a temporary hotspot join and restores whatever Linux was
/// doing beforehand. Only ever touches state Voltless itself created or
/// changed:
/// - `created_profile`, if `Some`, is deleted (it only exists if
///   [`connect_to_hotspot`] reported creating it).
/// - If there was a previous active connection, it's reactivated.
/// - Otherwise, if Wi-Fi was off before, it's turned back off.
/// - An existing NetworkManager profile that was merely reused is never
///   deleted, and a connection the user switched to mid-transfer is never
///   clobbered by an older snapshot.
pub async fn restore(snapshot: &NetworkSnapshot, created_profile: Option<&str>) -> Result<()> {
    if let Some(ssid) = created_profile {
        disconnect_hotspot(ssid).await.ok();
    }
    match &snapshot.previous_connection {
        Some(name) => {
            restore_connection(name).await.ok();
        }
        None => {
            if !snapshot.radio_was_enabled {
                let _ = Command::new("nmcli")
                    .args(["radio", "wifi", "off"])
                    .status()
                    .await;
            }
        }
    }
    Ok(())
}
