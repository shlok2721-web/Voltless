//! Bluetooth Classic RFCOMM control channel, built on `bluer` (BlueZ D-Bus
//! bindings). This is the single highest-risk file in the project in terms
//! of matching the exact API surface `bluer` 0.17 exposes — the profile
//! registration / connection-handoff pattern below reflects the documented
//! shape of that crate, but has not been compiled against it. If `cargo
//! build` reports mismatches here, this is the first place to look.
//!
//! Design: we register one RFCOMM profile under a custom UUID. BlueZ treats
//! both sides symmetrically — whether the connection was initiated by us
//! (`connect_profile`) or by the phone, BlueZ hands the resulting socket to
//! our profile handle. A future Android app registers an SPP/RFCOMM service
//! advertising the same UUID so BlueZ (and Android's BluetoothAdapter) can
//! match the two sides.

use anyhow::{anyhow, Context, Result};
use bluer::rfcomm::{Profile, ProfileHandle, Stream as RfcommStream};
use bluer::{Adapter, Address, Session};
use futures::StreamExt;
use uuid::Uuid;

/// Custom UUID identifying our control protocol. Pick any UUID you like, but
/// keep it fixed across the Linux and future Android implementations.
pub const CONTROL_UUID: Uuid = Uuid::from_u128(0x7b1a9b5c_2b7e_4b9b_9b1a_7f3c1e2d4a01);

pub struct BtControl {
    pub adapter: Adapter,
    profile_handle: ProfileHandle,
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
        adapter.set_powered(true).await.ok();

        let profile = Profile {
            uuid: CONTROL_UUID,
            name: Some("airdrop-lan-control".to_string()),
            require_authentication: Some(true),
            require_authorization: Some(false),
            auto_connect: Some(true),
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

    /// MVP supports exactly one paired device: the first bonded device BlueZ
    /// reports on this adapter.
    pub async fn find_paired_device(&self) -> Result<Address> {
        for addr in self.adapter.device_addresses().await? {
            let device = self.adapter.device(addr)?;
            if device.is_paired().await.unwrap_or(false) {
                return Ok(addr);
            }
        }
        Err(anyhow!(
            "no paired Bluetooth device found; pair your phone first (bluetoothctl or your DE's Bluetooth settings)"
        ))
    }

    /// Ask BlueZ to establish our control profile's RFCOMM channel to `addr`,
    /// then receive the resulting stream from the profile handle.
    pub async fn connect(&mut self, addr: Address) -> Result<RfcommStream> {
        let device = self.adapter.device(addr)?;
        if !device.is_connected().await.unwrap_or(false) {
            // Best effort general BT connection; connect_profile below is
            // what actually matters for our RFCOMM channel.
            let _ = device.connect().await;
        }
        device
            .connect_profile(&CONTROL_UUID)
            .await
            .context("failed to connect control profile")?;

        let req = self
            .profile_handle
            .next()
            .await
            .ok_or_else(|| anyhow!("profile handle closed before connection arrived"))?;
        req.accept().context("failed to accept RFCOMM connection")
    }

    /// Block until the phone connects to us (used for reconnect / listening).
    pub async fn accept_incoming(&mut self) -> Result<RfcommStream> {
        let req = self
            .profile_handle
            .next()
            .await
            .ok_or_else(|| anyhow!("profile handle closed"))?;
        req.accept().context("failed to accept RFCOMM connection")
    }
}
