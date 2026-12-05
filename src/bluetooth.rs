//! Bluetooth Classic RFCOMM control channel, built on `bluer` (BlueZ D-Bus
//! bindings). This is the single highest-risk file in the project in terms
//! of matching the exact API surface `bluer` 0.17 exposes -- the profile
//! registration / connection-handoff pattern below reflects the documented
//! shape of that crate, but has not been compiled against it. If `cargo
//! build` reports mismatches here, this is the first place to look.
//!
//! Design: we register one RFCOMM profile under a custom UUID. BlueZ treats
//! both sides symmetrically -- whether the connection was initiated by us
//! (`connect_profile`) or by the phone, BlueZ hands the resulting socket to
//! our profile handle. A future Android app registers an SPP/RFCOMM service
//! advertising the same UUID so BlueZ (and Android's BluetoothAdapter) can
//! match the two sides.
//!
//! Only the single device address stored in the keyring is ever treated as
//! "the" phone. [`BtControl::list_paired_devices`] exists solely for the
//! one-time bootstrap case (nothing registered yet); day-to-day connects
//! and reconnects always target that one saved address, never "whichever
//! device happens to be bonded".

use anyhow::{anyhow, Context, Result};
use bluer::rfcomm::{Profile, ProfileHandle, Stream as RfcommStream};
use bluer::{Adapter, Address, Device, Session};
use futures::StreamExt;
use std::sync::atomic::{AtomicBool, AtomicU8, Ordering};
use std::time::Duration;
use uuid::Uuid;

/// Serialises every *outgoing* Bluetooth connect on this laptop: the control
/// channel (profile connect, SDP lookup, raw RFCOMM probes) and the clipboard
/// channel (`clipboard.rs`) both go through it. BlueZ and the controller handle
/// one connect/SDP per device at a time -- a second one started meanwhile fails
/// with "InProgress"/"Operation already in progress" or stalls both -- and on a
/// combo Wi-Fi/Bluetooth card (the usual laptop chip) paging the phone also
/// steals air time from Wi-Fi. The clipboard and a file transfer used to dial
/// at the same moment; now whoever is second waits its turn.
static BT_DIAL_LOCK: tokio::sync::Mutex<()> = tokio::sync::Mutex::const_new(());

/// Quiet time kept after each dial before the next one may start.
const BT_SETTLE: Duration = Duration::from_millis(400);

/// Runs `fut` while holding the global Bluetooth dial lock, then keeps the lock
/// for [`BT_SETTLE`]. Never call this from inside another `with_bt_dial` (the
/// lock is not re-entrant).
pub async fn with_bt_dial<T, F: std::future::Future<Output = T>>(fut: F) -> T {
    let _guard = BT_DIAL_LOCK.lock().await;
    let out = fut.await;
    tokio::time::sleep(BT_SETTLE).await;
    out
}

/// True while a file transfer (either direction) is running. The clipboard
/// backend waits instead of dialling Bluetooth in the middle of one.
pub static TRANSFER_ACTIVE: AtomicBool = AtomicBool::new(false);

/// Marks a transfer as running for as long as it is alive.
pub struct TransferGuard;

impl TransferGuard {
    pub fn new() -> Self {
        TRANSFER_ACTIVE.store(true, Ordering::SeqCst);
        TransferGuard
    }
}

impl Drop for TransferGuard {
    fn drop(&mut self) {
        TRANSFER_ACTIVE.store(false, Ordering::SeqCst);
    }
}

/// RFCOMM channel the phone's control service last answered on (0 = unknown).
/// Tried first by the direct-connect fallback so it never has to probe blindly.
pub static LAST_CONTROL_CHANNEL: AtomicU8 = AtomicU8::new(0);

/// How long `connect` waits for BlueZ to hand over the RFCOMM socket after
/// `connect_profile` succeeded.
const CONNECT_HANDOFF_TIMEOUT: Duration = Duration::from_secs(15);

/// Custom UUID identifying our control protocol. Pick any UUID you like, but
/// keep it fixed across the Linux and future Android implementations.
pub const CONTROL_UUID: Uuid = Uuid::from_u128(0x7b1a9b5c_2b7e_4b9b_9b1a_7f3c1e2d4a01);

pub struct BtControl {
    pub adapter: Adapter,
    profile_handle: ProfileHandle,
}

/// A bonded device, as shown to the user when registering a phone for the
/// first time.
#[derive(Debug, Clone)]
pub struct PairedDevice {
    pub address: Address,
    pub name: String,
    /// Best-effort classification of "this is plausibly a phone running
    /// Voltless", used to stop an unrelated bonded peripheral (a speaker, a
    /// pair of earbuds, a smartwatch, ...) from ever being auto-selected as
    /// the registered device. See `is_plausible_phone` for how this is
    /// decided.
    pub likely_phone: bool,
    /// True if BlueZ reports a device class that can never be the phone
    /// (speaker/headset, keyboard/mouse, wearable, toy) and the device does
    /// not advertise our service.
    pub excluded: bool,
    /// Human-readable device class, for diagnostics.
    pub class_desc: String,
}

/// Bluetooth "Class of Device" major device class field (bits 8-12 of the
/// 24-bit CoD value BlueZ exposes via `Device::class`). See the Bluetooth
/// Assigned Numbers spec, "Baseband" document, section on Class of Device.
mod cod_major {
    pub const MASK: u32 = 0x1F;
    pub const SHIFT: u32 = 8;
    pub const COMPUTER: u32 = 0x01;
    pub const PHONE: u32 = 0x02;
    pub const AUDIO_VIDEO: u32 = 0x04;
    pub const WEARABLE: u32 = 0x07;
    pub const TOY: u32 = 0x08;
    pub const PERIPHERAL: u32 = 0x05;
}

fn major_device_class(class: u32) -> u32 {
    (class >> cod_major::SHIFT) & cod_major::MASK
}

/// Decides whether a bonded device is a plausible candidate for "the
/// registered phone", filtering out unrelated peripherals like the
/// Bluetooth speaker (`S101` / `Speaker(dumb)`) that was previously being
/// auto-selected instead of the actual Android phone.
///
/// Two independent signals, either of which is sufficient:
/// 1. The device advertises our own `CONTROL_UUID` SPP service -- i.e. it is
///    actually running Voltless. This is the strongest possible signal and,
///    when present, is trusted outright regardless of device class.
/// 2. Failing that (the phone may not have connected yet, so BlueZ may not
///    have cached its SDP records), the device's Class-of-Device major
///    class is "Phone" or "Computer" and explicitly NOT one of the classes
///    that can never be an Android companion phone: Audio/Video (speakers,
///    headsets, soundbars), Peripheral (keyboards/mice), Wearable, or Toy.
///    Unlike (1), this is a heuristic -- it can't positively confirm the
///    device runs Voltless -- so callers should treat it as "worth offering
///    to the user", not "safe to auto-register silently" when more than one
///    such candidate exists.
/// True only for devices that are positively NOT a phone/computer: a known
/// bad major class and no Voltless service. Unknown/unresolved classes are
/// NOT excluded -- BlueZ often has no class cached for a bonded phone, and
/// treating that as "not a phone" is what made discovery find nothing.
async fn is_excluded(device: &Device) -> bool {
    if let Ok(Some(uuids)) = device.uuids().await {
        if uuids.contains(&CONTROL_UUID) {
            return false;
        }
    }
    match device.class().await {
        Ok(Some(class)) => matches!(
            major_device_class(class),
            cod_major::AUDIO_VIDEO | cod_major::PERIPHERAL | cod_major::WEARABLE | cod_major::TOY
        ),
        _ => false,
    }
}

async fn class_description(device: &Device) -> String {
    match device.class().await {
        Ok(Some(class)) => match major_device_class(class) {
            cod_major::COMPUTER => "computer".into(),
            cod_major::PHONE => "phone".into(),
            cod_major::AUDIO_VIDEO => "audio/video".into(),
            cod_major::PERIPHERAL => "peripheral".into(),
            cod_major::WEARABLE => "wearable".into(),
            cod_major::TOY => "toy".into(),
            other => format!("class {other}"),
        },
        _ => "unknown class".into(),
    }
}

async fn is_plausible_phone(device: &Device) -> bool {
    if let Ok(Some(uuids)) = device.uuids().await {
        if uuids.contains(&CONTROL_UUID) {
            return true;
        }
    }
    match device.class().await {
        Ok(Some(class)) => {
            let major = major_device_class(class);
            matches!(major, cod_major::PHONE | cod_major::COMPUTER)
                && !matches!(
                    major,
                    cod_major::AUDIO_VIDEO
                        | cod_major::PERIPHERAL
                        | cod_major::WEARABLE
                        | cod_major::TOY
                )
        }
        // No class reported at all: BlueZ hasn't resolved it yet. Rather
        // than silently treat an unknown device as a candidate phone (which
        // is exactly how the speaker got picked before), be explicit that
        // we don't know -- callers surface this as "unconfirmed" instead of
        // auto-selecting it.
        _ => false,
    }
}

/// Powers `adapter` on if it isn't already, then verifies it actually took
/// effect -- BlueZ's `set_powered` can succeed at the D-Bus call level while
/// the underlying radio is still coming up. Shared by the control channel
/// and the clipboard channel (`clipboard.rs`).
pub async fn ensure_adapter_powered(adapter: &Adapter) -> Result<()> {
    if adapter.is_powered().await.unwrap_or(false) {
        return Ok(());
    }
    if adapter.set_powered(true).await.is_err() {
        // Usually a soft rfkill block (airplane mode / a hotkey).
        let _ = tokio::process::Command::new("rfkill")
            .args(["unblock", "bluetooth"])
            .status()
            .await;
        tokio::time::sleep(Duration::from_millis(500)).await;
        adapter
            .set_powered(true)
            .await
            .context("failed to power on the Bluetooth adapter (check permissions / rfkill)")?;
    }
    for _ in 0..24 {
        if adapter.is_powered().await.unwrap_or(false) {
            return Ok(());
        }
        tokio::time::sleep(Duration::from_millis(250)).await;
    }
    Err(anyhow!(
        "Bluetooth adapter did not report powered-on in time"
    ))
}

/// Asks the phone's SDP server (L2CAP PSM 1) which RFCOMM channel(s) the
/// service `uuid` lives on -- the same lookup `sdptool search` does, but
/// without relying on BlueZ's cache. An empty list means the phone is
/// reachable but is NOT advertising that service.
pub async fn find_rfcomm_channels_for(addr: Address, uuid: Uuid) -> Result<Vec<u8>> {
    use tokio::io::{AsyncReadExt, AsyncWriteExt};
    let sa = bluer::l2cap::SocketAddr::new(addr, bluer::AddressType::BrEdr, 1);
    let mut s = tokio::time::timeout(Duration::from_secs(8), bluer::l2cap::Stream::connect(sa))
        .await
        .map_err(|_| anyhow!("SDP connect timed out"))?
        .context("SDP connect failed")?;

    let mut data: Vec<u8> = Vec::new();
    let mut cont: Vec<u8> = Vec::new();
    for tid in 1u16..=8 {
        // ServiceSearchAttributeRequest for our 128-bit UUID, asking for
        // the ProtocolDescriptorList (attribute 0x0004) only.
        let mut params: Vec<u8> = vec![0x35, 0x11, 0x1C];
        params.extend_from_slice(uuid.as_bytes());
        params.extend_from_slice(&[0x02, 0x00]); // max attribute bytes
        params.extend_from_slice(&[0x35, 0x03, 0x09, 0x00, 0x04]);
        params.push(cont.len() as u8);
        params.extend_from_slice(&cont);
        let mut pdu = vec![0x06];
        pdu.extend_from_slice(&tid.to_be_bytes());
        pdu.extend_from_slice(&(params.len() as u16).to_be_bytes());
        pdu.extend_from_slice(&params);
        s.write_all(&pdu).await?;

        let mut buf = vec![0u8; 4096];
        let n = tokio::time::timeout(Duration::from_secs(5), s.read(&mut buf))
            .await
            .map_err(|_| anyhow!("SDP reply timed out"))??;
        buf.truncate(n);
        if n < 7 || buf[0] != 0x07 {
            return Err(anyhow!(
                "unexpected SDP reply (pdu 0x{:02x}, {n} bytes)",
                buf.first().copied().unwrap_or(0)
            ));
        }
        let list_len = u16::from_be_bytes([buf[5], buf[6]]) as usize;
        let end = (7 + list_len).min(buf.len());
        data.extend_from_slice(&buf[7..end]);
        let cont_len = buf.get(end).copied().unwrap_or(0) as usize;
        if cont_len == 0 {
            break;
        }
        cont = buf[end + 1..(end + 1 + cont_len).min(buf.len())].to_vec();
    }

    // Within the record: UUID16 0x0003 (RFCOMM) followed by uint8 channel.
    let mut channels = Vec::new();
    for w in data.windows(5) {
        if w[0] == 0x19 && w[1] == 0x00 && w[2] == 0x03 && w[3] == 0x08 && !channels.contains(&w[4])
        {
            channels.push(w[4]);
        }
    }
    Ok(channels)
}

impl BtControl {
    pub async fn new() -> Result<Self> {
        let session = Session::new()
            .await
            .context("failed to open BlueZ session")?;
        let adapter = session
            .default_adapter()
            .await
            .context("no default Bluetooth adapter")?;

        let profile = Profile {
            uuid: CONTROL_UUID,
            name: Some("airdrop-lan-control".to_string()),
            require_authentication: Some(true),
            require_authorization: Some(false),
            // BlueZ must NOT open RFCOMM channels on its own: an unrequested
            // connection has no clear dialer/acceptor, which is what made both
            // ends wait for the other's Hello. We connect explicitly instead.
            auto_connect: Some(false),
            ..Default::default()
        };
        let profile_handle = session
            .register_profile(profile)
            .await
            .context("failed to register RFCOMM profile with BlueZ")?;

        Ok(Self {
            adapter,
            profile_handle,
        })
    }

    /// Whether the Bluetooth adapter is currently powered on.
    pub async fn is_powered(&self) -> Result<bool> {
        Ok(self.adapter.is_powered().await?)
    }

    /// Powers the adapter on if it isn't already, then verifies it actually
    /// took effect -- BlueZ's `set_powered` can succeed at the D-Bus call
    /// level while the underlying radio is still coming up.
    pub async fn ensure_powered(&self) -> Result<()> {
        ensure_adapter_powered(&self.adapter).await
    }

    /// Lists bonded/paired devices, for the one-time "which phone is this"
    /// bootstrap. Everyday connections never use this -- see the module
    /// docs.
    pub async fn list_paired_devices(&self) -> Result<Vec<PairedDevice>> {
        let mut out = Vec::new();
        for addr in self.adapter.device_addresses().await? {
            let device = self.adapter.device(addr)?;
            if device.is_paired().await.unwrap_or(false) {
                let name = device
                    .name()
                    .await
                    .ok()
                    .flatten()
                    .unwrap_or_else(|| addr.to_string());
                let likely_phone = is_plausible_phone(&device).await;
                let excluded = is_excluded(&device).await;
                let class_desc = class_description(&device).await;
                out.push(PairedDevice {
                    address: addr,
                    name,
                    likely_phone,
                    excluded,
                    class_desc,
                });
            }
        }
        Ok(out)
    }

    /// Same as [`list_paired_devices`](Self::list_paired_devices) but
    /// restricted to devices that plausibly are a phone (see
    /// `is_plausible_phone`). This -- never the raw bonded-device list -- is
    /// what the Wi-Fi/Bluetooth bootstrap in `controller.rs` auto-registers
    /// from, so an unrelated peripheral like a Bluetooth speaker can never
    /// be picked just because it happens to be the only (or first) bonded
    /// device.
    pub async fn list_candidate_phones(&self) -> Result<Vec<PairedDevice>> {
        Ok(self
            .list_paired_devices()
            .await?
            .into_iter()
            .filter(|d| d.likely_phone)
            .collect())
    }

    /// Looser second tier for the bootstrap: every paired device that is not
    /// positively ruled out (speaker, keyboard, watch...). Used only when the
    /// strict list is empty, e.g. BlueZ has no cached class for the phone.
    pub async fn list_fallback_candidates(&self) -> Result<Vec<PairedDevice>> {
        Ok(self
            .list_paired_devices()
            .await?
            .into_iter()
            .filter(|d| !d.excluded)
            .collect())
    }

    /// One-line summary of everything paired, for error messages.
    pub async fn describe_paired(&self) -> String {
        match self.list_paired_devices().await {
            Ok(d) if d.is_empty() => "no devices are paired with this laptop".to_string(),
            Ok(d) => d
                .iter()
                .map(|p| format!("{} [{}] ({})", p.name, p.address, p.class_desc))
                .collect::<Vec<_>>()
                .join(", "),
            Err(e) => format!("could not list paired devices: {e}"),
        }
    }

    /// Re-checks a specific, already-registered address against
    /// [`is_plausible_phone`]. Used defensively on every (re)connect, not
    /// just at bootstrap: a device registered by an older build (before this
    /// filtering existed), or a manually-set address, could still be a
    /// non-phone peripheral. Returns `Ok(true)` only when the device is
    /// bonded and passes the phone heuristic.
    pub async fn verify_is_plausible_phone(&self, addr: Address) -> Result<bool> {
        let device = self.device(addr)?;
        if !device.is_paired().await.unwrap_or(false) {
            return Ok(false);
        }
        Ok(is_plausible_phone(&device).await)
    }

    fn device(&self, addr: Address) -> Result<Device> {
        self.adapter
            .device(addr)
            .context("failed to look up Bluetooth device")
    }

    /// Ask BlueZ to establish our control profile's RFCOMM channel to
    /// `addr`, then receive the resulting stream from the profile handle.
    /// Fails fast, without attempting a connection, if `addr` isn't bonded
    /// -- we only ever talk to the one registered, paired phone.
    ///
    /// Runs under the global dial lock ([`with_bt_dial`]).
    pub async fn connect(&mut self, addr: Address) -> Result<RfcommStream> {
        self.ensure_powered().await?;
        with_bt_dial(self.connect_locked(addr)).await
    }

    async fn connect_locked(&mut self, addr: Address) -> Result<RfcommStream> {
        let device = self.device(addr)?;
        if !device.is_paired().await.unwrap_or(false) {
            return Err(anyhow!(
                "{addr} is not paired; pair it with your phone first (bluetoothctl or your DE's Bluetooth settings)"
            ));
        }
        // Defensive re-check, not just at bootstrap: this is what catches a
        // registration made before this filtering existed (the original
        // bug -- a speaker's address saved as "the phone") the next time we
        // actually try to use it, rather than only when it's first chosen.
        if is_excluded(&device).await {
            let name = device.name().await.ok().flatten().unwrap_or_default();
            return Err(anyhow!(
                "{addr} ({name}) is a speaker/headset/peripheral, not a phone; it will not be used. Set the phone's Bluetooth address in Settings instead."
            ));
        }
        if !device.is_connected().await.unwrap_or(false) {
            // Best effort only. `Device.Connect` tries every profile the phone
            // offers and often answers "profile unavailable" for a phone that
            // only has our custom service; `connect_profile` below (and the
            // raw RFCOMM fallback) bring the link up by themselves, so a
            // failure here must not abort the attempt.
            let _ = tokio::time::timeout(Duration::from_secs(8), device.connect()).await;
        }
        tokio::time::timeout(
            Duration::from_secs(12),
            device.connect_profile(&CONTROL_UUID),
        )
        .await
        .map_err(|_| anyhow!("failed to connect control profile (timed out)"))?
        .context("failed to connect control profile")?;

        // `connect_profile` returning does not guarantee BlueZ hands us the
        // socket; never wait on it forever.
        let req = tokio::time::timeout(CONNECT_HANDOFF_TIMEOUT, self.profile_handle.next())
            .await
            .map_err(|_| anyhow!("timed out waiting for the phone's RFCOMM connection"))?
            .ok_or_else(|| anyhow!("profile handle closed before connection arrived"))?;
        req.accept().context("failed to accept RFCOMM connection")
    }

    /// Makes sure the ACL link to `addr` is up (a plain `Device.Connect`).
    pub async fn ensure_acl(&self, addr: Address) -> Result<()> {
        self.ensure_powered().await?;
        let device = self.device(addr)?;
        if !device.is_connected().await.unwrap_or(false) {
            with_bt_dial(async {
                match tokio::time::timeout(Duration::from_secs(10), device.connect()).await {
                    Err(_) => Err(anyhow!("timed out connecting to {addr}")),
                    Ok(Err(e)) => Err(anyhow::Error::new(e)
                        .context(format!("failed to establish a Bluetooth link to {addr}"))),
                    Ok(Ok(())) => Ok(()),
                }
            })
            .await?;
        }
        Ok(())
    }

    /// Asks the phone's SDP server (L2CAP PSM 1) which RFCOMM channel(s) our
    /// service UUID lives on -- the same lookup `sdptool search` does, but
    /// without relying on BlueZ's cache. An empty list means the phone is
    /// reachable but is NOT advertising the Voltless service (the app's
    /// Bluetooth listener isn't running).
    pub async fn find_rfcomm_channels(&self, addr: Address) -> Result<Vec<u8>> {
        with_bt_dial(find_rfcomm_channels_for(addr, CONTROL_UUID)).await
    }

    /// Opens a raw RFCOMM socket straight to `addr` on `channel`, exactly
    /// like `rfcomm connect`. This needs no SDP record cached by BlueZ and
    /// no `connect_profile`, which is what fails ("failed to connect control
    /// profile") when BlueZ hasn't seen the phone's service record. The
    /// caller must verify what answered with the Hello handshake.
    pub async fn connect_direct(&self, addr: Address, channel: u8) -> Result<RfcommStream> {
        let sa = bluer::rfcomm::SocketAddr::new(addr, channel);
        with_bt_dial(async {
            match tokio::time::timeout(Duration::from_secs(5), RfcommStream::connect(sa)).await {
                Err(_) => Err(anyhow!("RFCOMM channel {channel} timed out")),
                Ok(Err(e)) => {
                    Err(anyhow::Error::new(e).context(format!("RFCOMM channel {channel} refused")))
                }
                Ok(Ok(stream)) => Ok(stream),
            }
        })
        .await
    }

    /// Block until any paired device connects to our control profile.
    /// Callers that care which device this is should check the returned
    /// stream's `peer_addr()` against the registered address -- this
    /// function itself can't filter by address (BlueZ hands us the profile
    /// connection regardless of which bonded device initiated it).
    pub async fn accept_incoming(&mut self) -> Result<RfcommStream> {
        let req = self
            .profile_handle
            .next()
            .await
            .ok_or_else(|| anyhow!("profile handle closed"))?;
        req.accept().context("failed to accept RFCOMM connection")
    }
}
