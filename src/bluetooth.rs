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
use std::time::Duration;
use uuid::Uuid;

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

    /// Whether the Bluetooth adapter is currently powered on.
    pub async fn is_powered(&self) -> Result<bool> {
        Ok(self.adapter.is_powered().await?)
    }

    /// Powers the adapter on if it isn't already, then verifies it actually
    /// took effect -- BlueZ's `set_powered` can succeed at the D-Bus call
    /// level while the underlying radio is still coming up.
    pub async fn ensure_powered(&self) -> Result<()> {
        if self.adapter.is_powered().await.unwrap_or(false) {
            return Ok(());
        }
        self.adapter
            .set_powered(true)
            .await
            .context("failed to power on the Bluetooth adapter (check permissions / rfkill)")?;
        for _ in 0..20 {
            if self.adapter.is_powered().await.unwrap_or(false) {
                return Ok(());
            }
            tokio::time::sleep(std::time::Duration::from_millis(250)).await;
        }
        Err(anyhow!(
            "Bluetooth adapter did not report powered-on in time"
        ))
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
                out.push(PairedDevice {
                    address: addr,
                    name,
                });
            }
        }
        Ok(out)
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
    pub async fn connect(&mut self, addr: Address) -> Result<RfcommStream> {
        self.ensure_powered().await?;
        let device = self.device(addr)?;
        if !device.is_paired().await.unwrap_or(false) {
            return Err(anyhow!(
                "{addr} is not paired; pair it with your phone first (bluetoothctl or your DE's Bluetooth settings)"
            ));
        }
        if !device.is_connected().await.unwrap_or(false) {
            device
                .connect()
                .await
                .with_context(|| format!("failed to establish a Bluetooth link to {addr}"))?;
        }
        device
            .connect_profile(&CONTROL_UUID)
            .await
            .context("failed to connect control profile")?;

        // `connect_profile` returning does not guarantee BlueZ hands us the
        // socket; never wait on it forever.
        let req = tokio::time::timeout(CONNECT_HANDOFF_TIMEOUT, self.profile_handle.next())
            .await
            .map_err(|_| anyhow!("timed out waiting for the phone's RFCOMM connection"))?
            .ok_or_else(|| anyhow!("profile handle closed before connection arrived"))?;
        req.accept().context("failed to accept RFCOMM connection")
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
