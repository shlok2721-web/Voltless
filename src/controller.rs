use crate::bluetooth::BtControl;
use crate::identity::{self, SelfIdentity};
use crate::protocol::{ControlMsg, Endpoint, REJECT_HOTSPOT_REQUIRED};
use crate::wifi_control::{self, WifiListener};
use crate::{discovery, keyring, settings, transfer, wifi};
use anyhow::{anyhow, Context, Result};
use bluer::rfcomm::Stream as RfcommStream;
use bluer::Address;
use rand::RngCore;
use sha2::{Digest, Sha256};
use std::collections::VecDeque;
use std::future::Future;
use std::net::SocketAddr;
use std::path::{Path, PathBuf};
use std::time::Duration;
use tokio::io::{AsyncBufReadExt, AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt, BufReader};
use tokio::net::{TcpListener, TcpStream};
use tokio::sync::{mpsc, watch};
use uuid::Uuid;

pub enum AppCommand {
    SendFile(PathBuf),
    CancelTransfer,
    Reconnect,
    /// Turn the laptop's Wi-Fi and Bluetooth radios on (clears rfkill blocks).
    EnableRadios,
    Forget,
    /// Manually set the phone's Bluetooth address (`AA:BB:CC:DD:EE:FF`).
    SetBluetoothMac(String),
    /// Change where received files are saved (`None` = `~/Downloads`).
    SetSaveDir(Option<PathBuf>),
}

pub enum UiEvent {
    DeviceStatus(String),
    Progress(f64),
    Status(String),
    TransferFinished { ok: bool, message: String },
}

/// Fixed local port used for both directions' listeners. One Android device
/// at a time, so a fixed port is fine. Must match `Wire.TRANSFER_PORT` on
/// Android.
const TRANSFER_PORT: u16 = 51117;

/// How long a single TCP connection attempt may take before we decide the
/// endpoint isn't reachable (yet).
const CONNECT_TIMEOUT: Duration = Duration::from_secs(4);

/// How long we keep retrying to reach the phone's endpoint right after
/// joining its hotspot (DHCP / ARP can lag the association by a few seconds).
const CONNECT_AFTER_JOIN: Duration = Duration::from_secs(20);

/// How long we'll wait for NetworkManager to hand us an IP address after
/// joining a hotspot.
const HOTSPOT_JOIN_TIMEOUT: Duration = Duration::from_secs(25);

/// How long the phone may take to answer an offer. The phone asks its user,
/// which can take up to a minute, so this is generous.
const ACCEPT_REPLY_TIMEOUT: Duration = Duration::from_secs(130);

/// Total time we wait, after the phone accepted, for it to give us a network
/// endpoint we can actually reach (it may first try the shared network, then
/// start a hotspot).
const PHONE_NETWORK_WAIT: Duration = Duration::from_secs(150);

/// How long we listen for the phone to connect to us when it is the uploader.
const PHONE_CONNECT_TIMEOUT: Duration = Duration::from_secs(90);

/// Priority 1 is Wi-Fi (see module docs for `ensure_link_any`). How long we
/// try the registered device's last-known endpoint directly before falling
/// back to a full mDNS discovery pass.
const WIFI_FAST_PATH_TIMEOUT: Duration = Duration::from_secs(3);
/// How long a full mDNS discovery pass is allowed to take before we give up
/// on Wi-Fi for this attempt and fall back to Bluetooth (Priority 2). The
/// pass ends the moment the registered phone answers, so a generous ceiling
/// costs nothing when the phone is there, and gives a slow responder (phone
/// radio asleep, multicast filtered by power save) a fair chance.
const WIFI_DISCOVERY_TIMEOUT: Duration = Duration::from_secs(6);

/// Upper bound for one complete Wi-Fi dial to a single address: TCP connect
/// plus the `Hello`/`HelloAck` exchange, against a peer found by mDNS.
const WIFI_DIAL_TIMEOUT: Duration = Duration::from_secs(6);

/// Ceiling for dialling all addresses a discovered phone advertised (two
/// rounds, 700 ms apart), so a phone with several interfaces cannot make the
/// Wi-Fi attempt drag on before Bluetooth gets its turn.
const WIFI_DIAL_TOTAL: Duration = Duration::from_secs(14);

/// How long we keep retrying the phone's shared-network endpoint before
/// concluding it is not reachable that way. Must stay below the phone's
/// `DIRECT_WAIT_MS` (12 s): one 4 s attempt was too brittle, because the first
/// packet to a phone whose Wi-Fi radio is in power save is often lost.
const SHARED_NET_CONNECT_WINDOW: Duration = Duration::from_secs(7);

/// Highest RFCOMM channel probed blindly when the phone's SDP server cannot be
/// asked (it used to be 30, which hammered the phone with connections).
const PROBE_MAX_CHANNEL: u8 = 12;

/// Message used for every user-initiated cancellation, so it can be told
/// apart from a real failure.
const CANCELLED: &str = "transfer cancelled";

fn cancelled() -> anyhow::Error {
    anyhow!(CANCELLED)
}

fn is_cancelled(e: &anyhow::Error) -> bool {
    e.to_string().contains(CANCELLED)
}

pub async fn run_controller(
    mut cmd_rx: mpsc::UnboundedReceiver<AppCommand>,
    ui_tx: mpsc::UnboundedSender<UiEvent>,
) {
    let mut bt = match BtControl::new().await {
        Ok(bt) => bt,
        Err(e) => {
            let _ = ui_tx.send(UiEvent::Status(format!("Bluetooth init failed: {e}")));
            return;
        }
    };

    // This install's own persistent identity (never a MAC/SSID/IP).
    let me = match identity::load_or_create_self() {
        Ok(me) => me,
        Err(e) => {
            let _ = ui_tx.send(UiEvent::Status(format!("Identity init failed: {e}")));
            return;
        }
    };

    // Wi-Fi control listener + mDNS advertisement. Neither is fatal: if the
    // network side can't come up we simply stay Bluetooth-only.
    let wifi_listener = match WifiListener::bind().await {
        Ok(l) => Some(l),
        Err(e) => {
            let _ = ui_tx.send(UiEvent::Status(format!(
                "Wi-Fi control listener unavailable: {e}"
            )));
            None
        }
    };
    // Held for its Drop (unregisters the mDNS service on exit).
    let _advertiser = match discovery::Advertiser::start(
        me.device_id,
        &local_device_name(),
        wifi_control::CONTROL_PORT,
    ) {
        Ok(a) => Some(a),
        Err(e) => {
            let _ = ui_tx.send(UiEvent::Status(format!("Wi-Fi discovery unavailable: {e}")));
            None
        }
    };

    // A manually configured address (Settings) wins over the keyring entry.
    let mut device_addr: Option<Address> =
        match settings::load().bt_mac.and_then(|m| m.trim().parse().ok()) {
            Some(a) => Some(a),
            None => match keyring::load_device().await {
                Ok(Some((mac, _name))) => mac.parse().ok(),
                _ => None,
            },
        };

    // The registered device's persistent ID, if one has completed a
    // handshake before. Updated whenever a handshake succeeds.
    let mut device_id: Option<Uuid> = identity::only_known_device().map(|k| k.device_id);

    if device_addr.is_none() {
        if let Some((addr, name)) = bootstrap_bt(&bt, &ui_tx).await {
            device_addr = Some(addr);
            let _ = keyring::save_device(&addr.to_string(), &name).await;
        }
    }

    let _ = ui_tx.send(match (device_addr, device_id) {
        (Some(a), _) => UiEvent::DeviceStatus(format!("Registered: {a}")),
        (None, Some(id)) => UiEvent::DeviceStatus(format!("Registered device: {id}")),
        (None, None) => UiEvent::DeviceStatus("No paired device found".into()),
    });

    let mut link: Option<ControlChannel> = None;

    // Try to come up already connected rather than waiting passively for
    // the first SendFile or incoming request.
    if let Err(e) = ensure_link_any(
        &mut bt,
        &me,
        &mut device_addr,
        &mut device_id,
        &mut link,
        &ui_tx,
    )
    .await
    {
        let _ = ui_tx.send(UiEvent::DeviceStatus(format!("Not connected: {e}")));
    }

    let mut pending_commands = VecDeque::new();
    // Scans kicked off by the phone's "hotspot starting" signal while idle.
    let mut idle_scan: Option<wifi::ScanBurst> = None;

    // Background reconnect: after a drop (phone asleep, Wi-Fi roamed, out of
    // range) the link is re-established quietly, with a growing pause so an
    // absent phone is not paged all day: 30 s, 60 s, 2 min, then every 5 min.
    let mut reconnect_failures: u32 = 0;
    let mut next_reconnect: Option<std::time::Instant> = None;

    loop {
        if link.is_some() {
            reconnect_failures = 0;
            next_reconnect = None;
        } else if next_reconnect.is_none() {
            let wait = match reconnect_failures {
                0 => 30,
                1 => 60,
                2 => 120,
                _ => 300,
            };
            next_reconnect = Some(std::time::Instant::now() + Duration::from_secs(wait));
        }
        let reconnect_at = if link.is_none() { next_reconnect } else { None };

        tokio::select! {
            _ = async {
                match reconnect_at {
                    Some(t) => tokio::time::sleep_until(tokio::time::Instant::from_std(t)).await,
                    None => std::future::pending::<()>().await,
                }
            } => {
                next_reconnect = None;
                // Never compete with a running transfer; try again next round.
                if link.is_none() && !crate::bluetooth::TRANSFER_ACTIVE.load(std::sync::atomic::Ordering::SeqCst) {
                    match ensure_link_any(
                        &mut bt, &me, &mut device_addr, &mut device_id, &mut link, &ui_tx,
                    )
                    .await
                    {
                        Ok(()) => reconnect_failures = 0,
                        Err(_) => reconnect_failures = reconnect_failures.saturating_add(1),
                    }
                }
            }

            cmd = async {
                if let Some(cmd) = pending_commands.pop_front() {
                    Some(cmd)
                } else {
                    cmd_rx.recv().await
                }
            } => {
                let Some(cmd) = cmd else { break };
                match cmd {
                    AppCommand::SendFile(path) => {
                        if let Err(e) = ensure_link_any(
                            &mut bt,
                            &me,
                            &mut device_addr,
                            &mut device_id,
                            &mut link,
                            &ui_tx,
                        )
                        .await
                        {
                            let _ = ui_tx.send(UiEvent::TransferFinished {
                                ok: false,
                                message: format!("Connection failed: {e}"),
                            });
                            continue;
                        }
                        // Take the channel out of `link` so the transfer
                        // borrows an owned local instead of `link` itself,
                        // which lets us put it back (or drop it) afterwards.
                        let mut ctrl = link.take().expect("ensure_link_any just populated it");
                        let (ctx, crx) = watch::channel(false);
                        let result = drive(
                            do_send(&mut ctrl, &path, &ui_tx, crx),
                            ctx,
                            &mut cmd_rx,
                            &mut pending_commands,
                        )
                        .await;
                        match &result {
                            Ok(()) => link = Some(ctrl),
                            Err(e) if !is_link_broken(e) => link = Some(ctrl),
                            Err(_) => {} // link stays None: channel is presumed dead
                        }
                        if let Err(e) = result {
                            let _ = ui_tx.send(UiEvent::TransferFinished {
                                ok: false,
                                message: e.to_string(),
                            });
                        }
                    }
                    AppCommand::CancelTransfer => {
                        let _ = ui_tx.send(UiEvent::Status("No active transfer".into()));
                    }
                    AppCommand::Reconnect => {
                        link = None;
                        if let Err(e) = ensure_link_any(
                            &mut bt,
                            &me,
                            &mut device_addr,
                            &mut device_id,
                            &mut link,
                            &ui_tx,
                        )
                        .await
                        {
                            let _ = ui_tx.send(UiEvent::DeviceStatus(format!("Reconnect failed: {e}")));
                        }
                    }
                    AppCommand::EnableRadios => {
                        let wifi_res = wifi::enable_radio().await;
                        let bt_res = bt.ensure_powered().await;
                        let _ = ui_tx.send(UiEvent::Status(format!(
                            "Wi-Fi: {}; Bluetooth: {}",
                            wifi_res.map(|_| "on".to_string()).unwrap_or_else(|e| format!("failed ({e})")),
                            bt_res.map(|_| "on".to_string()).unwrap_or_else(|e| format!("failed ({e})")),
                        )));
                    }
                    AppCommand::SetBluetoothMac(raw) => {
                        let raw = raw.trim().to_uppercase();
                        match raw.parse::<Address>() {
                            Ok(addr) => {
                                let mut cfg = settings::load();
                                cfg.bt_mac = Some(addr.to_string());
                                let _ = settings::save(&cfg);
                                let _ = keyring::save_device(&addr.to_string(), "Phone").await;
                                device_addr = Some(addr);
                                link = None;
                                let _ = ui_tx.send(UiEvent::DeviceStatus(format!("Registered: {addr}")));
                                if let Err(e) = ensure_link_any(
                                    &mut bt, &me, &mut device_addr, &mut device_id, &mut link, &ui_tx,
                                )
                                .await
                                {
                                    let _ = ui_tx.send(UiEvent::DeviceStatus(format!("Not connected: {e}")));
                                }
                            }
                            Err(_) => {
                                let _ = ui_tx.send(UiEvent::Status(format!(
                                    "'{raw}' is not a valid Bluetooth address (expected AA:BB:CC:DD:EE:FF)"
                                )));
                            }
                        }
                    }
                    AppCommand::SetSaveDir(dir) => {
                        let mut cfg = settings::load();
                        cfg.save_dir = dir.map(|d| d.to_string_lossy().to_string());
                        let _ = settings::save(&cfg);
                        let _ = ui_tx.send(UiEvent::Status(format!(
                            "Received files will be saved to {}",
                            settings::save_dir().display()
                        )));
                    }
                    AppCommand::Forget => {
                        let mut cfg = settings::load();
                        cfg.bt_mac = None;
                        let _ = settings::save(&cfg);
                        let _ = keyring::forget_device().await;
                        let _ = identity::forget_all();
                        device_addr = None;
                        device_id = None;
                        link = None;
                        let _ = ui_tx.send(UiEvent::DeviceStatus("No paired device".into()));
                    }
                }
            }

            // Always listen for a new RFCOMM connection, even while we hold
            // one: the phone opens its own socket when *it* starts a transfer
            // and has no existing channel (or thinks the old one is dead).
            // The newest connection from the registered phone wins; the old
            // one is dropped.
            incoming = bt.accept_incoming() => {
                match incoming {
                    Ok(stream) => {
                        // BlueZ only hands us connections from *paired* devices
                        // (the profile requires authentication), and the
                        // Hello/HelloAck device-ID check below is the real
                        // identity test. So a differing Bluetooth address no
                        // longer causes a rejection by itself: if the ID
                        // matches (or nothing is registered), the actual
                        // address is adopted.
                        let peer_bt = stream.peer_addr().ok().map(|p| p.addr);
                        let mut ch = ControlChannel::from_bluetooth(stream);
                        match bluetooth_handshake(&mut ch, &me).await {
                            Ok(peer) => {
                                record_peer(&peer, "bluetooth", None, &mut device_id, &mut device_addr).await;
                                if let Some(a) = peer_bt {
                                    adopt_bt_addr(a, &peer.name, peer.device_id, &mut device_addr).await;
                                }
                                link = Some(ch);
                                let _ = ui_tx.send(UiEvent::DeviceStatus("Connected (Bluetooth)".into()));
                            }
                            Err(e) => {
                                let _ = ui_tx.send(UiEvent::Status(format!("Bluetooth handshake failed: {e}")));
                            }
                        }
                    }
                    Err(e) => {
                        let _ = ui_tx.send(UiEvent::Status(format!("Bluetooth listener error: {e}")));
                        // Never spin if the profile handle is gone for good.
                        tokio::time::sleep(Duration::from_secs(1)).await;
                    }
                }
            }

            // Incoming Wi-Fi control connection (the phone dialing us after
            // finding our mDNS advertisement). Same acceptance rule as the
            // Bluetooth arm: the persistent device ID in `Hello` must match
            // the registered one, or -- if nothing is registered yet -- the
            // first device to complete a handshake becomes the registered one.
            incoming = async {
                match &wifi_listener {
                    Some(l) => l.accept().await,
                    None => std::future::pending().await,
                }
            } => {
                match incoming {
                    Ok((stream, peer_addr)) => {
                        let mut ch = ControlChannel::from_wifi(stream);
                        match server_handshake(&mut ch, &me, device_id).await {
                            Ok(Some(peer)) => {
                                let endpoint = SocketAddr::new(peer_addr.ip(), wifi_control::CONTROL_PORT).to_string();
                                record_peer(&peer, "wifi", Some(&endpoint), &mut device_id, &mut device_addr).await;
                                link = Some(ch);
                                let _ = ui_tx.send(UiEvent::DeviceStatus("Connected (Wi-Fi)".into()));
                            }
                            Ok(None) => {
                                let _ = ui_tx.send(UiEvent::Status(
                                    "Rejected a Wi-Fi connection: device ID does not match the registered phone".into(),
                                ));
                            }
                            Err(e) => {
                                let _ = ui_tx.send(UiEvent::Status(format!("Wi-Fi handshake failed: {e}")));
                            }
                        }
                    }
                    Err(e) => {
                        let _ = ui_tx.send(UiEvent::Status(format!("Wi-Fi listener error: {e}")));
                        tokio::time::sleep(Duration::from_secs(1)).await;
                    }
                }
            }

            // Unsolicited messages on the established connection -- today
            // that's only ever the phone pushing a file at us
            // (`ReceiveRequest`).
            msg = async {
                match &mut link {
                    Some(ctrl) => ctrl.recv().await,
                    None => std::future::pending::<Result<ControlMsg>>().await,
                }
            }, if link.is_some() => {
                match msg {
                    Ok(m @ ControlMsg::ReceiveRequest { .. }) => {
                        // keep scanning if credentials are coming; the join itself scans too
                        let _keep = idle_scan.take();
                        let mut ctrl = link.take().expect("link is Some in this branch");
                        let (ctx, crx) = watch::channel(false);
                        let result = drive(
                            handle_receive_request(&mut ctrl, m, &ui_tx, crx),
                            ctx,
                            &mut cmd_rx,
                            &mut pending_commands,
                        )
                        .await;
                        match &result {
                            Ok(()) => link = Some(ctrl),
                            Err(e) if !is_link_broken(e) => link = Some(ctrl),
                            Err(_) => {} // link stays None: channel is presumed dead
                        }
                        if let Err(e) = result {
                            let _ = ui_tx.send(UiEvent::TransferFinished {
                                ok: false,
                                message: e.to_string(),
                            });
                        }
                    }
                    // Late `Done` / `Cancel` for a session that has already
                    // finished: expected, and must not overwrite the status
                    // line the user is reading.
                    Ok(ControlMsg::Done { .. }) | Ok(ControlMsg::Cancel { .. }) => {}
                    Ok(ControlMsg::HotspotStarting { .. }) => {
                        if !wifi::radio_enabled().await.unwrap_or(true) {
                            let _ = wifi::enable_radio().await;
                        }
                        idle_scan = Some(wifi::ScanBurst::start());
                        let _ = ui_tx.send(UiEvent::Status("Phone is starting its hotspot; scanning...".into()));
                    }
                    Ok(other) => {
                        eprintln!(
                            "voltless: ignored unexpected control message for session {}",
                            other.session_id()
                        );
                    }
                    Err(e) => {
                        link = None;
                        let _ = ui_tx.send(UiEvent::DeviceStatus(format!(
                            "Disconnected: {e} (reconnecting in the background)"
                        )));
                        // First retry soon: a brief Wi-Fi hiccup should heal quickly.
                        reconnect_failures = 0;
                        next_reconnect = None;
                    }
                }
            }
        }
    }
}

/// Runs a transfer future while still servicing the UI command channel:
/// `CancelTransfer` flips `cancel_tx`, anything else is queued for later.
async fn drive<F>(
    fut: F,
    cancel_tx: watch::Sender<bool>,
    cmd_rx: &mut mpsc::UnboundedReceiver<AppCommand>,
    pending: &mut VecDeque<AppCommand>,
) -> Result<()>
where
    F: Future<Output = Result<()>>,
{
    tokio::pin!(fut);
    loop {
        tokio::select! {
            result = &mut fut => return result,
            command = cmd_rx.recv() => match command {
                Some(AppCommand::CancelTransfer) => {
                    let _ = cancel_tx.send(true);
                }
                Some(command) => pending.push_back(command),
                None => {
                    let _ = cancel_tx.send(true);
                    return Err(anyhow!("command channel closed"));
                }
            },
        }
    }
}

/// One-time Bluetooth bootstrap when nothing is registered: pick the phone
/// from the paired devices. Strict tier first (phone/computer class or our
/// service UUID), then a looser tier that only drops devices positively known
/// not to be phones. Exactly one candidate is required; otherwise the user is
/// told what was seen and how to fix it (pair, or set the address in Settings).
async fn bootstrap_bt(
    bt: &BtControl,
    ui_tx: &mpsc::UnboundedSender<UiEvent>,
) -> Option<(Address, String)> {
    let mut c = bt.list_candidate_phones().await.unwrap_or_default();
    if c.is_empty() {
        c = bt.list_fallback_candidates().await.unwrap_or_default();
    }
    match c.len() {
        1 => Some((c[0].address, c[0].name.clone())),
        0 => {
            let seen = bt.describe_paired().await;
            let _ = ui_tx.send(UiEvent::Status(format!(
                "No paired phone found ({seen}). Pair the phone, or enter its Bluetooth address in Settings."
            )));
            None
        }
        _ => {
            let names = c
                .iter()
                .map(|d| format!("{} [{}]", d.name, d.address))
                .collect::<Vec<_>>()
                .join(", ");
            let _ = ui_tx.send(UiEvent::Status(format!(
                "Several paired devices could be the phone ({names}). Enter the right Bluetooth address in Settings."
            )));
            None
        }
    }
}

/// Connects (if not already connected) to the registered device and stores
/// the resulting persistent control channel in `link`. A no-op if `link` is
/// already populated, so callers can call this freely before every
/// operation without tearing down a healthy connection.
///
/// Priority 1 is Wi-Fi: the registered device's last-known endpoint
/// (fast path), then mDNS discovery by device ID. With nothing registered,
/// a bootstrap discovery pass is used and accepted only if exactly one peer
/// is found. Priority 2 is Bluetooth. Either way the same `Hello`/`HelloAck`
/// handshake runs, and the result is persisted via `identity::remember`.
async fn ensure_link_any(
    bt: &mut BtControl,
    me: &SelfIdentity,
    device_addr: &mut Option<Address>,
    device_id: &mut Option<Uuid>,
    link: &mut Option<ControlChannel>,
    ui_tx: &mpsc::UnboundedSender<UiEvent>,
) -> Result<()> {
    if link.is_some() {
        return Ok(());
    }

    // Make sure the radios are on: Wi-Fi is Priority 1 (and is needed to join
    // the phone's hotspot later), Bluetooth is the way to wake the phone up.
    if !wifi::radio_enabled().await.unwrap_or(true) {
        let _ = ui_tx.send(UiEvent::Status("Turning Wi-Fi on...".into()));
        let _ = wifi::enable_radio().await;
        tokio::time::sleep(Duration::from_secs(2)).await; // let NetworkManager reconnect a known network
    }
    if let Err(e) = bt.ensure_powered().await {
        let _ = ui_tx.send(UiEvent::Status(format!("Could not turn Bluetooth on: {e}")));
    }

    // Priority 1: Wi-Fi.
    let _ = ui_tx.send(UiEvent::Status("Looking for your phone on Wi-Fi...".into()));
    let wifi_note = match try_wifi(me, *device_id).await {
        Ok(Some((ch, peer, endpoint))) => {
            record_peer(
                &peer,
                "wifi",
                Some(&endpoint.to_string()),
                device_id,
                device_addr,
            )
            .await;
            *link = Some(ch);
            let _ = ui_tx.send(UiEvent::DeviceStatus(format!(
                "Connected over Wi-Fi: {}",
                peer.name
            )));
            return Ok(());
        }
        Ok(None) => "phone not found on Wi-Fi".to_string(),
        Err(e) => format!("Wi-Fi failed: {e}"),
    };

    // Priority 2: Bluetooth. The address comes from the keyring registration
    // or, for a device first learned over Wi-Fi, from its Hello `bt_address`.
    let known = match *device_addr {
        Some(a) => Some(a),
        None => device_id
            .and_then(identity::lookup)
            .and_then(|k| k.bt_address)
            .and_then(|s| s.parse::<Address>().ok()),
    };
    let addr = match known {
        Some(a) => a,
        None => match bootstrap_bt(bt, ui_tx).await {
            Some((a, name)) => {
                let _ = keyring::save_device(&a.to_string(), &name).await;
                a
            }
            None => {
                return Err(anyhow!(
                    "{wifi_note}, and no Bluetooth device is registered (set the phone's Bluetooth address in Settings)"
                ))
            }
        },
    };
    let _ = ui_tx.send(UiEvent::Status(format!(
        "{wifi_note}; connecting over Bluetooth..."
    )));
    let (ch, peer) = bt_link(bt, addr, me, ui_tx)
        .await
        .map_err(|e| anyhow!("{wifi_note}; {e}"))?;
    record_peer(&peer, "bluetooth", None, device_id, device_addr).await;
    let _ = identity::set_bt_address(peer.device_id, &addr.to_string());
    if device_addr.is_none() {
        *device_addr = Some(addr);
    }
    *link = Some(ch);
    let _ = ui_tx.send(UiEvent::DeviceStatus(format!(
        "Connected over Bluetooth: {addr}"
    )));
    Ok(())
}

/// Opens a verified Bluetooth control channel to `addr`, trying every way
/// there is, in order, until one answers as Voltless:
///   1. BlueZ `connect_profile` (uses the cached SDP record),
///   2. the RFCOMM channel(s) the phone's SDP server names, directly,
///   3. every other RFCOMM channel 1..=30 (what `rfkill`-style tools like
///      `rfcomm connect` do), skipping ones that speak some other protocol.
/// The whole thing is retried once, because the first attempt often only
/// wakes the link up.
async fn bt_link(
    bt: &mut BtControl,
    addr: Address,
    me: &SelfIdentity,
    ui_tx: &mpsc::UnboundedSender<UiEvent>,
) -> Result<(ControlChannel, PeerIdentity)> {
    let mut errors: Vec<String> = Vec::new();
    for attempt in 0..2 {
        if attempt > 0 {
            let _ = ui_tx.send(UiEvent::Status("Bluetooth: retrying...".into()));
            tokio::time::sleep(Duration::from_millis(1500)).await;
        }
        match bt.connect(addr).await {
            Ok(stream) => {
                let mut ch = ControlChannel::from_bluetooth(stream);
                match bluetooth_handshake(&mut ch, me).await {
                    Ok(peer) => return Ok((ch, peer)),
                    Err(e) => errors.push(format!("profile: {e}")),
                }
            }
            Err(e) => errors.push(format!("profile: {e}")),
        }
        let _ = ui_tx.send(UiEvent::Status(
            "Bluetooth profile connect failed; trying direct RFCOMM...".into(),
        ));
        // Blind channel probing is a last resort: only on the second round.
        match bt_direct_link(bt, addr, me, ui_tx, attempt > 0).await {
            Ok(r) => return Ok(r),
            Err(e) => errors.push(format!("direct: {e}")),
        }
    }
    errors.dedup();
    Err(anyhow!("Bluetooth failed ({})", errors.join("; ")))
}

/// Direct RFCOMM: the channel(s) the phone's SDP names, then the channel that
/// worked last time. Only when the phone's SDP server could not be asked at all
/// (and `allow_probe` is set) are a few low channels tried blindly, never the
/// clipboard service's channel. Each is checked with the Hello handshake, which
/// gives up quickly on channels that belong to other services.
async fn bt_direct_link(
    bt: &BtControl,
    addr: Address,
    me: &SelfIdentity,
    ui_tx: &mpsc::UnboundedSender<UiEvent>,
    allow_probe: bool,
) -> Result<(ControlChannel, PeerIdentity)> {
    // Best effort only: the SDP query below brings the link up by itself.
    let _ = bt.ensure_acl(addr).await;
    let mut sdp_answered = false;
    let mut order: Vec<u8> = match bt.find_rfcomm_channels(addr).await {
        Ok(c) if !c.is_empty() => {
            sdp_answered = true;
            let _ = ui_tx.send(UiEvent::Status(format!(
                "Phone advertises Voltless on RFCOMM channel(s) {c:?}"
            )));
            c
        }
        Ok(_) => {
            sdp_answered = true;
            let _ = ui_tx.send(UiEvent::Status(
                "Phone does not advertise Voltless over SDP (is the Voltless app running on the phone?)".into(),
            ));
            Vec::new()
        }
        Err(e) => {
            let _ = ui_tx.send(UiEvent::Status(format!("SDP lookup failed ({e})")));
            Vec::new()
        }
    };
    let advertised = order.len();
    let last_good =
        crate::bluetooth::LAST_CONTROL_CHANNEL.load(std::sync::atomic::Ordering::Relaxed);
    if last_good != 0 && !order.contains(&last_good) {
        order.push(last_good);
    }
    if advertised == 0 && allow_probe {
        // Never poke the clipboard service's channel with a control Hello.
        let clip = crate::bluetooth::with_bt_dial(crate::bluetooth::find_rfcomm_channels_for(
            addr,
            crate::clipboard::CLIP_UUID,
        ))
        .await
        .unwrap_or_default();
        let _ = ui_tx.send(UiEvent::Status(format!(
            "Probing RFCOMM channels 1..={PROBE_MAX_CHANNEL}{}",
            if sdp_answered {
                " (SDP reported none)"
            } else {
                ""
            }
        )));
        for ch in 1..=PROBE_MAX_CHANNEL {
            if !order.contains(&ch) && !clip.contains(&ch) {
                order.push(ch);
            }
        }
    }
    let mut last = anyhow!("no RFCOMM channel on {addr} answered as Voltless");
    for (i, channel) in order.into_iter().enumerate() {
        let stream = match bt.connect_direct(addr, channel).await {
            Ok(s) => s,
            Err(e) => {
                if i < advertised {
                    last = e;
                }
                continue;
            }
        };
        let mut ch = ControlChannel::from_bluetooth(stream);
        // Probed (unadvertised) channels get a shorter leash.
        let limit = if i < advertised {
            HANDSHAKE_TIMEOUT
        } else {
            Duration::from_millis(2500)
        };
        match tokio::time::timeout(limit, bluetooth_handshake(&mut ch, me)).await {
            Ok(Ok(peer)) => {
                crate::bluetooth::LAST_CONTROL_CHANNEL
                    .store(channel, std::sync::atomic::Ordering::Relaxed);
                let _ = ui_tx.send(UiEvent::Status(format!(
                    "Connected over Bluetooth (RFCOMM channel {channel})"
                )));
                return Ok((ch, peer));
            }
            Ok(Err(e)) => last = anyhow!("channel {channel}: {e}"),
            Err(_) => last = anyhow!("channel {channel}: no answer"),
        }
        drop(ch);
        tokio::time::sleep(Duration::from_millis(300)).await;
    }
    Err(last)
}

/// Keeps the stored Bluetooth address in line with the address the
/// handshake-verified phone actually connected from.
async fn adopt_bt_addr(
    actual: Address,
    name: &str,
    peer_id: Uuid,
    device_addr: &mut Option<Address>,
) {
    // Also kept in the identity registry, so the clipboard channel can find the
    // phone without depending on the (sometimes locked) Secret Service keyring.
    let _ = identity::set_bt_address(peer_id, &actual.to_string());
    if *device_addr == Some(actual) {
        return;
    }
    *device_addr = Some(actual);
    let _ = keyring::save_device(&actual.to_string(), name).await;
    let mut cfg = settings::load();
    if cfg.bt_mac.is_some() {
        cfg.bt_mac = Some(actual.to_string());
        let _ = settings::save(&cfg);
    }
}

/// One Wi-Fi attempt. `Ok(None)` means "peer not there / not unambiguous";
/// `Err` means something went wrong (e.g. wrong device). Callers fall back
/// to Bluetooth in both cases.
async fn try_wifi(
    me: &SelfIdentity,
    device_id: Option<Uuid>,
) -> Result<Option<(ControlChannel, PeerIdentity, SocketAddr)>> {
    match device_id {
        Some(id) => {
            // Fast path: last endpoint we reached this device on.
            let last = identity::lookup(id)
                .and_then(|k| k.last_endpoint)
                .and_then(|e| e.parse::<SocketAddr>().ok());
            if let Some(ep) = last {
                if let Ok(r) = wifi_dial(ep, me, Some(id), WIFI_FAST_PATH_TIMEOUT).await {
                    return Ok(Some(r));
                }
            }
            // Slow path: find it by device ID over mDNS.
            match discovery::find_device(id, WIFI_DISCOVERY_TIMEOUT).await? {
                Some(peer) => dial_peer(&peer, me, Some(id)).await.map(Some),
                None => Ok(None),
            }
        }
        None => {
            let peers = discovery::discover(WIFI_DISCOVERY_TIMEOUT).await?;
            let mine = me.device_id;
            let mut others: Vec<_> = peers
                .into_iter()
                .filter(|p| p.device_id != Some(mine))
                .collect();
            if others.len() == 1 {
                let peer = others.remove(0);
                dial_peer(&peer, me, None).await.map(Some)
            } else {
                Ok(None)
            }
        }
    }
}

/// TCP connect + client handshake against one endpoint, bounded by `timeout`.
async fn wifi_dial(
    ep: SocketAddr,
    me: &SelfIdentity,
    expected: Option<Uuid>,
    timeout: Duration,
) -> Result<(ControlChannel, PeerIdentity, SocketAddr)> {
    tokio::time::timeout(timeout, async {
        let stream = wifi_control::connect(ep).await?;
        let mut ch = ControlChannel::from_wifi(stream);
        let peer = client_handshake(&mut ch, me, expected).await?;
        Ok::<_, anyhow::Error>((ch, peer, ep))
    })
    .await
    .map_err(|_| anyhow!("timed out reaching {ep}"))?
}

/// Tries each advertised address of a discovered peer (IPv4 first), twice,
/// within an overall ceiling. Link-local and loopback addresses are skipped
/// unless nothing else was advertised.
async fn dial_peer(
    peer: &discovery::DiscoveredPeer,
    me: &SelfIdentity,
    expected: Option<Uuid>,
) -> Result<(ControlChannel, PeerIdentity, SocketAddr)> {
    let all = wifi_control::candidate_addrs(&peer.addrs, peer.port);
    let mut addrs: Vec<SocketAddr> = all
        .iter()
        .copied()
        .filter(|a| match a.ip() {
            std::net::IpAddr::V4(v4) => !v4.is_link_local() && !v4.is_loopback(),
            std::net::IpAddr::V6(v6) => !v6.is_loopback() && (v6.segments()[0] & 0xffc0) != 0xfe80,
        })
        .collect();
    if addrs.is_empty() {
        addrs = all;
    }
    addrs.sort_by_key(|a| !a.is_ipv4());
    addrs.truncate(4);
    if addrs.is_empty() {
        return Err(anyhow!("{} advertised no addresses", peer.name));
    }
    tokio::time::timeout(WIFI_DIAL_TOTAL, dial_addrs(&addrs, me, expected))
        .await
        .map_err(|_| anyhow!("timed out reaching {}", peer.name))?
}

async fn dial_addrs(
    addrs: &[SocketAddr],
    me: &SelfIdentity,
    expected: Option<Uuid>,
) -> Result<(ControlChannel, PeerIdentity, SocketAddr)> {
    let mut last_err = anyhow!("no address to dial");
    for round in 0..2 {
        for ep in addrs {
            match wifi_dial(*ep, me, expected, WIFI_DIAL_TIMEOUT).await {
                Ok(r) => return Ok(r),
                Err(e) => last_err = e,
            }
        }
        if round == 0 {
            tokio::time::sleep(Duration::from_millis(700)).await;
        }
    }
    Err(last_err)
}

/// Persists what a successful handshake taught us (spec: fast-path
/// reconnect) and updates the in-memory registration state.
async fn record_peer(
    peer: &PeerIdentity,
    transport: &str,
    endpoint: Option<&str>,
    device_id: &mut Option<Uuid>,
    device_addr: &mut Option<Address>,
) {
    *device_id = Some(peer.device_id);
    let ssid = if transport == "wifi" {
        wifi::current_status().await.ok().and_then(|s| s.ssid)
    } else {
        None
    };
    if transport == "bluetooth" {
        // A bonded phone is the registered phone, whatever ID it now has.
        let _ = identity::keep_only(peer.device_id);
    }
    let _ = identity::remember(
        peer.device_id,
        &peer.name,
        transport,
        ssid.as_deref(),
        endpoint,
        peer.bt_address.as_deref(),
    );
    // A device first learned over Wi-Fi may tell us its Bluetooth address.
    if device_addr.is_none() {
        if let Some(addr) = peer
            .bt_address
            .as_deref()
            .and_then(|s| s.parse::<Address>().ok())
        {
            *device_addr = Some(addr);
            let _ = keyring::save_device(&addr.to_string(), &peer.name).await;
        }
    }
}

/// Best-effort classification of "was that error the control channel
/// dying" (worth dropping `link` and reconnecting next time) versus some
/// unrelated failure (Wi-Fi, file I/O, user cancellation) where the
/// Bluetooth link itself is presumably still fine.
fn is_link_broken(e: &anyhow::Error) -> bool {
    let msg = e.to_string();
    msg.contains("control channel closed")
        || msg.contains("Broken pipe")
        || msg.contains("Connection reset")
        || msg.contains("not connected")
        || msg.contains("connect control profile")
}

/// Which physical link a [`ControlChannel`] is running over. Purely for
/// status text and error messages -- the message framing and every protocol
/// rule above this layer is identical either way.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum Transport {
    Bluetooth,
    Wifi,
}

impl Transport {
    fn label(self) -> &'static str {
        match self {
            Transport::Bluetooth => "Bluetooth",
            Transport::Wifi => "Wi-Fi",
        }
    }
}

/// The persistent, newline-delimited-JSON control link to the registered
/// device, over whichever transport is currently in use. Bluetooth
/// (`ControlChannel::from_bluetooth`) and Wi-Fi (`ControlChannel::from_wifi`)
/// produce the exact same type so the rest of this module -- every
/// `send`/`recv`, every transfer flow below -- does not need to know or care
/// which one it is talking over. This is what makes "Wi-Fi first, Bluetooth
/// fallback" possible without duplicating the whole control-flow state
/// machine per transport.
struct ControlChannel {
    transport: Transport,
    reader: BufReader<Box<dyn AsyncRead + Unpin + Send>>,
    writer: Box<dyn AsyncWrite + Unpin + Send>,
    /// Bytes of a line that has been started but not finished. Kept in the
    /// struct (not a local) so `recv` is cancellation-safe: if it is dropped
    /// by a `select!` mid-line, the next call resumes the same line.
    line: Vec<u8>,
    /// Consecutive lines that were not JSON at all. A few means we are
    /// talking to some other RFCOMM service (OBEX, HFP, a vendor protocol...),
    /// not Voltless, and the channel is abandoned instead of waited on.
    garbage: u8,
}

impl ControlChannel {
    fn from_bluetooth(stream: RfcommStream) -> Self {
        let (read_half, write_half) = tokio::io::split(stream);
        Self {
            transport: Transport::Bluetooth,
            reader: BufReader::new(Box::new(read_half)),
            writer: Box::new(write_half),
            line: Vec::new(),
            garbage: 0,
        }
    }

    fn from_wifi(stream: TcpStream) -> Self {
        let (read_half, write_half) = tokio::io::split(stream);
        Self {
            transport: Transport::Wifi,
            reader: BufReader::new(Box::new(read_half)),
            writer: Box::new(write_half),
            line: Vec::new(),
            garbage: 0,
        }
    }

    async fn send(&mut self, msg: &ControlMsg) -> Result<()> {
        let mut json = serde_json::to_vec(msg)?;
        json.push(b'\n');
        self.writer.write_all(&json).await?;
        self.writer.flush().await?;
        Ok(())
    }

    /// Next well-formed message. Lines that don't parse (for example a
    /// message type from a newer peer) are skipped rather than treated as a
    /// dead channel.
    async fn recv(&mut self) -> Result<ControlMsg> {
        loop {
            let n = self.reader.read_until(b'\n', &mut self.line).await?;
            if self.line.len() > 1 << 20 {
                self.line.clear();
                return Err(anyhow!("control line too long; not a Voltless channel"));
            }
            if n == 0 || self.line.last() != Some(&b'\n') {
                self.line.clear();
                return Err(anyhow!("{} control channel closed", self.transport.label()));
            }
            let raw = std::mem::take(&mut self.line);
            let text = String::from_utf8_lossy(&raw);
            let trimmed = text.trim();
            if trimmed.is_empty() {
                continue;
            }
            match serde_json::from_str::<ControlMsg>(trimmed) {
                Ok(msg) => {
                    self.garbage = 0;
                    return Ok(msg);
                }
                Err(e) => {
                    if trimmed.starts_with('{') {
                        // Valid-looking JSON we don't understand (newer peer): skip.
                        eprintln!("voltless: ignoring unknown control message: {e}");
                    } else {
                        self.garbage += 1;
                        if self.garbage >= 2 {
                            return Err(anyhow!(
                                "this {} channel is not speaking the Voltless protocol",
                                self.transport.label()
                            ));
                        }
                    }
                }
            }
        }
    }

    /// Next message belonging to `session_id`. Messages for other sessions
    /// (a late `Done` from the previous transfer, say) are discarded.
    async fn recv_session(&mut self, session_id: &str) -> Result<ControlMsg> {
        loop {
            let msg = self.recv().await?;
            if msg.session_id() == session_id {
                return Ok(msg);
            }
        }
    }
}

/// Runs the dialer's half of the `Hello`/`HelloAck` identity handshake
/// (`protocol::ControlMsg::Hello`) on a freshly established channel, over
/// *either* transport: Bluetooth bonding authenticates the physical link,
/// but says nothing about the app-level persistent device ID
/// (`identity.rs`), and a bare Wi-Fi TCP connection authenticates nothing at
/// all. Running the identical exchange both ways means device identity is
/// learned and verified the same way regardless of which transport
/// connected first -- see point 9 of the spec, "keep device authentication
/// independent of the transport being used".
///
/// `expected` is the device ID we already have registered, if any; `None`
/// is the one-time bootstrap case. Returns the verified peer identity.
async fn client_handshake(
    ch: &mut ControlChannel,
    me: &SelfIdentity,
    expected: Option<Uuid>,
) -> Result<PeerIdentity> {
    let hello = ControlMsg::Hello {
        session_id: crate::protocol::HANDSHAKE_SESSION.to_string(),
        device_id: me.device_id.to_string(),
        device_name: local_device_name(),
        transports: vec!["wifi".to_string(), "bluetooth".to_string()],
        bt_address: None, // the laptop's own Bluetooth address isn't needed: Android already has it from pairing.
    };
    ch.send(&hello).await.context("failed to send Hello")?;

    let reply = tokio::time::timeout(HANDSHAKE_TIMEOUT, ch.recv())
        .await
        .map_err(|_| anyhow!("timed out waiting for the peer's HelloAck"))??;
    let ControlMsg::HelloAck {
        device_id,
        device_name,
        accepted,
        bt_address,
        ..
    } = reply
    else {
        return Err(anyhow!("expected HelloAck, got {reply:?}"));
    };
    if !accepted {
        return Err(anyhow!(
            "the peer refused the connection (unrecognized device)"
        ));
    }
    let peer_id = Uuid::parse_str(&device_id).context("peer sent a malformed device id")?;
    if let Some(expected) = expected {
        if peer_id != expected {
            return Err(anyhow!(
                "connected to the wrong device: expected {expected}, got {peer_id} ({device_name})"
            ));
        }
    }
    Ok(PeerIdentity {
        device_id: peer_id,
        name: device_name,
        bt_address,
    })
}

/// Handshake for Bluetooth channels. Unlike Wi-Fi/TCP, an RFCOMM channel may
/// have been opened by either side (we dialled, the phone dialled, or BlueZ
/// handed us a channel), so there is no fixed dialer/acceptor. Both ends
/// therefore send `Hello` immediately and answer the other's `Hello` with a
/// `HelloAck`; the exchange is done when we hold the peer's `HelloAck`
/// (and, if it also said Hello, we have answered that).
///
/// Bluetooth bonding already authenticated the link, so a different device ID
/// than the one we remember is not an error: the phone was reinstalled or its
/// data was cleared. The new ID is adopted by the caller (`record_peer`).
async fn bluetooth_handshake(ch: &mut ControlChannel, me: &SelfIdentity) -> Result<PeerIdentity> {
    ch.send(&ControlMsg::Hello {
        session_id: crate::protocol::HANDSHAKE_SESSION.to_string(),
        device_id: me.device_id.to_string(),
        device_name: local_device_name(),
        transports: vec!["wifi".to_string(), "bluetooth".to_string()],
        bt_address: None,
    })
    .await
    .context("failed to send Hello")?;

    let overall = tokio::time::Instant::now() + HANDSHAKE_TIMEOUT;
    let mut limit = overall;
    let mut ack: Option<PeerIdentity> = None;
    let mut hello: Option<PeerIdentity> = None;
    loop {
        if ack.is_some() && hello.is_some() {
            break;
        }
        let msg = match tokio::time::timeout_at(limit, ch.recv()).await {
            Ok(m) => m?,
            Err(_) => {
                if ack.is_some() || hello.is_some() {
                    break;
                }
                return Err(anyhow!("timed out waiting for the peer's HelloAck"));
            }
        };
        match msg {
            ControlMsg::Hello {
                device_id,
                device_name,
                bt_address,
                ..
            } => {
                let id = Uuid::parse_str(&device_id).context("peer sent a malformed device id")?;
                ch.send(&ControlMsg::HelloAck {
                    session_id: crate::protocol::HANDSHAKE_SESSION.to_string(),
                    device_id: me.device_id.to_string(),
                    device_name: local_device_name(),
                    accepted: true,
                    bt_address: None,
                })
                .await
                .context("failed to send HelloAck")?;
                hello = Some(PeerIdentity {
                    device_id: id,
                    name: device_name,
                    bt_address,
                });
            }
            ControlMsg::HelloAck {
                device_id,
                device_name,
                accepted,
                bt_address,
                ..
            } => {
                if !accepted {
                    return Err(anyhow!(
                        "the phone refused the connection (it is an older Voltless build that remembers a different laptop; update the app or choose the laptop again in its Settings)"
                    ));
                }
                let id = Uuid::parse_str(&device_id).context("peer sent a malformed device id")?;
                ack = Some(PeerIdentity {
                    device_id: id,
                    name: device_name,
                    bt_address,
                });
                // The peer's own Hello usually arrives within moments; do not
                // wait long for it though (older peers never send one).
                limit = limit.min(tokio::time::Instant::now() + PEER_HELLO_GRACE);
            }
            _ => {} // anything else before the handshake completes is not ours
        }
    }
    ack.or(hello)
        .ok_or_else(|| anyhow!("handshake produced no peer identity"))
}

const PEER_HELLO_GRACE: Duration = Duration::from_millis(1500);

/// What a successful handshake tells us about the peer.
struct PeerIdentity {
    device_id: Uuid,
    name: String,
    bt_address: Option<String>,
}

/// The acceptor's half of the handshake: wait for the peer's `Hello`, decide
/// whether to accept it, and reply. Returns `Ok(None)` for a deliberate,
/// already-communicated rejection (device ID mismatch); the caller should
/// drop the connection either way after that.
async fn server_handshake(
    ch: &mut ControlChannel,
    me: &SelfIdentity,
    expected: Option<Uuid>,
) -> Result<Option<PeerIdentity>> {
    let msg = tokio::time::timeout(HANDSHAKE_TIMEOUT, ch.recv())
        .await
        .map_err(|_| anyhow!("timed out waiting for the peer's Hello"))??;
    let ControlMsg::Hello {
        device_id,
        device_name,
        bt_address,
        ..
    } = msg
    else {
        return Err(anyhow!("expected Hello as the first message, got {msg:?}"));
    };
    let peer_id = Uuid::parse_str(&device_id).context("peer sent a malformed device id")?;
    let accepted = match expected {
        Some(want) => want == peer_id,
        None => true,
    };

    ch.send(&ControlMsg::HelloAck {
        session_id: crate::protocol::HANDSHAKE_SESSION.to_string(),
        device_id: me.device_id.to_string(),
        device_name: local_device_name(),
        accepted,
        bt_address: None,
    })
    .await
    .context("failed to send HelloAck")?;

    if accepted {
        Ok(Some(PeerIdentity {
            device_id: peer_id,
            name: device_name,
            bt_address,
        }))
    } else {
        Ok(None)
    }
}

/// How long either side of a `Hello`/`HelloAck` exchange may take.
const HANDSHAKE_TIMEOUT: Duration = Duration::from_secs(5);

fn local_device_name() -> String {
    std::env::var("HOSTNAME")
        .ok()
        .filter(|s| !s.is_empty())
        .or_else(|| hostname_from_command())
        .unwrap_or_else(|| "Archbook".to_string())
}

fn hostname_from_command() -> Option<String> {
    std::process::Command::new("hostname")
        .output()
        .ok()
        .and_then(|o| String::from_utf8(o.stdout).ok())
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty())
}

async fn sha256_file(path: &Path) -> Result<String> {
    let mut f = tokio::fs::File::open(path).await?;
    let mut hasher = Sha256::new();
    let mut buf = vec![0u8; 64 * 1024];
    loop {
        let n = f.read(&mut buf).await?;
        if n == 0 {
            break;
        }
        hasher.update(&buf[..n]);
    }
    Ok(hex::encode(hasher.finalize()))
}

/// Picks the next available destination path for an incoming file, so a
/// repeat filename never silently clobbers (or outright fails against) an
/// existing one: `name.ext`, `name (1).ext`, `name (2).ext`, ...
async fn unique_destination(dir: &Path, filename: &str) -> PathBuf {
    let candidate = dir.join(filename);
    if tokio::fs::metadata(&candidate).await.is_err() {
        return candidate;
    }
    let (stem, ext) = match filename.rsplit_once('.') {
        Some((s, e)) if !s.is_empty() => (s.to_string(), format!(".{e}")),
        _ => (filename.to_string(), String::new()),
    };
    for n in 1..10_000u32 {
        let candidate = dir.join(format!("{stem} ({n}){ext}"));
        if tokio::fs::metadata(&candidate).await.is_err() {
            return candidate;
        }
    }
    // We give up trying to find a free name; the receive path's `create_new`
    // still refuses to silently overwrite whatever's there.
    dir.join(filename)
}

/// Remembers what we changed about the Wi-Fi connection so it can always be
/// put back, whether the transfer succeeded, failed or was cancelled.
#[derive(Default)]
struct NetGuard {
    snapshot: Option<wifi::NetworkSnapshot>,
    created_profile: Option<String>,
}

impl NetGuard {
    async fn restore(self) {
        if let Some(snap) = self.snapshot {
            wifi::restore(&snap, self.created_profile.as_deref())
                .await
                .ok();
        }
    }
}

/// Joins the phone's hotspot (recording what to undo in `guard`) and waits
/// for an IP address.
async fn join_hotspot(
    ssid: &str,
    password: Option<&str>,
    guard: &mut NetGuard,
    ui_tx: &mpsc::UnboundedSender<UiEvent>,
    cancel_rx: &mut watch::Receiver<bool>,
) -> Result<()> {
    let _ = ui_tx.send(UiEvent::Status(format!("Joining {ssid}...")));
    if guard.snapshot.is_none() {
        guard.snapshot = wifi::snapshot().await.ok();
    }
    if !wifi::radio_enabled().await.unwrap_or(true) {
        tokio::select! {
            _ = cancel_rx.changed() => return Err(cancelled()),
            result = wifi::enable_radio() => result?,
        }
    }
    let created = tokio::select! {
        _ = cancel_rx.changed() => return Err(cancelled()),
        result = wifi::connect_to_hotspot(ssid, password) => result?,
    };
    if created {
        guard.created_profile = Some(ssid.to_string());
    }
    tokio::select! {
        _ = cancel_rx.changed() => return Err(cancelled()),
        result = wifi::wait_until_connected(HOTSPOT_JOIN_TIMEOUT) => { result?; }
    }
    Ok(())
}

/// One bounded TCP connection attempt. `Ok(None)` means "not reachable";
/// `Err` only ever means the user cancelled.
async fn try_connect(
    endpoint: &Endpoint,
    timeout: Duration,
    cancel_rx: &mut watch::Receiver<bool>,
) -> Result<Option<TcpStream>> {
    tokio::select! {
        _ = cancel_rx.changed() => Err(cancelled()),
        result = tokio::time::timeout(
            timeout,
            TcpStream::connect((endpoint.ip.as_str(), endpoint.port)),
        ) => match result {
            Ok(Ok(stream)) => {
                let _ = stream.set_nodelay(true);
                Ok(Some(stream))
            }
            _ => Ok(None),
        },
    }
}

/// Keeps trying `try_connect` for up to `total`.
async fn connect_with_retries(
    endpoint: &Endpoint,
    total: Duration,
    cancel_rx: &mut watch::Receiver<bool>,
) -> Result<Option<TcpStream>> {
    let deadline = tokio::time::Instant::now() + total;
    loop {
        if let Some(stream) = try_connect(endpoint, CONNECT_TIMEOUT, cancel_rx).await? {
            return Ok(Some(stream));
        }
        if tokio::time::Instant::now() >= deadline {
            return Ok(None);
        }
        tokio::select! {
            _ = cancel_rx.changed() => return Err(cancelled()),
            _ = tokio::time::sleep(Duration::from_millis(500)) => {}
        }
    }
}

/// After the phone accepted our offer: wait for its `HotspotInfo` message(s)
/// and turn them into a connected TCP stream. The phone may first offer a
/// shared-network endpoint without credentials and, if we can't reach it,
/// follow up with hotspot credentials; we keep listening until the deadline.
async fn connect_to_phone(
    ctrl: &mut ControlChannel,
    session_id: &str,
    guard: &mut NetGuard,
    ui_tx: &mpsc::UnboundedSender<UiEvent>,
    cancel_rx: &mut watch::Receiver<bool>,
) -> Result<TcpStream> {
    let deadline = tokio::time::Instant::now() + PHONE_NETWORK_WAIT;
    let _ = ui_tx.send(UiEvent::Status("Waiting for the phone's network...".into()));
    let mut _scan: Option<wifi::ScanBurst> = None;
    loop {
        let msg = tokio::select! {
            _ = cancel_rx.changed() => return Err(cancelled()),
            result = tokio::time::timeout_at(deadline, ctrl.recv_session(session_id)) => match result {
                Ok(msg) => msg?,
                Err(_) => return Err(anyhow!("timed out waiting for the phone's network details")),
            },
        };
        match msg {
            ControlMsg::HotspotStarting { .. } => {
                // The phone is switching its hotspot on right now: start looking for it.
                if !wifi::radio_enabled().await.unwrap_or(true) {
                    let _ = wifi::enable_radio().await;
                }
                _scan = Some(wifi::ScanBurst::start());
                let _ = ui_tx.send(UiEvent::Status(
                    "Phone is starting its hotspot; scanning...".into(),
                ));
            }
            ControlMsg::HotspotInfo {
                ssid,
                password,
                endpoint,
                ..
            } => {
                let ssid = ssid.filter(|s| !s.is_empty());
                let password = password.filter(|p| !p.is_empty());

                // Only dial straight away if that can plausibly work: either
                // no credentials were offered (shared network), or we are
                // already on the offered network.
                let status = wifi::current_status().await.unwrap_or_default();
                let try_direct = match ssid.as_deref() {
                    Some(want) => {
                        status.ip.is_some()
                            && wifi::matches_registered_hotspot(&status, Some(want), None)
                    }
                    None => true,
                };
                if try_direct {
                    let _ = ui_tx.send(UiEvent::Status("Connecting to the phone...".into()));
                    // Retry for a few seconds instead of one 4 s shot: the first packets to a
                    // phone on the same Wi-Fi are often lost while its radio wakes up, and giving
                    // up here makes the phone start a hotspot it did not need.
                    if let Some(stream) =
                        connect_with_retries(&endpoint, SHARED_NET_CONNECT_WINDOW, cancel_rx)
                            .await?
                    {
                        return Ok(stream);
                    }
                }

                match ssid {
                    Some(ssid) => {
                        // Never report an nmcli failure before the Wi-Fi channel itself
                        // has been tried: nmcli often errors or times out while the
                        // association actually completes a moment later.
                        if let Err(join_err) =
                            join_hotspot(&ssid, password.as_deref(), guard, ui_tx, cancel_rx).await
                        {
                            if is_cancelled(&join_err) {
                                return Err(join_err);
                            }
                            let _ = ui_tx.send(UiEvent::Status(format!(
                                "Join reported a problem ({join_err}); trying the phone's Wi-Fi endpoint anyway..."
                            )));
                            return match connect_with_retries(
                                &endpoint,
                                Duration::from_secs(25),
                                cancel_rx,
                            )
                            .await?
                            {
                                Some(stream) => Ok(stream),
                                None => Err(join_err),
                            };
                        }
                        let _ = ui_tx.send(UiEvent::Status("Connecting to the phone...".into()));
                        return match connect_with_retries(&endpoint, CONNECT_AFTER_JOIN, cancel_rx)
                            .await?
                        {
                            Some(stream) => Ok(stream),
                            None => Err(anyhow!(
                                "joined {ssid} but could not reach the phone at {}:{}",
                                endpoint.ip,
                                endpoint.port
                            )),
                        };
                    }
                    None => {
                        // Shared network didn't work and no credentials yet:
                        // the phone should follow up with a hotspot.
                        let _ = ui_tx.send(UiEvent::Status(
                            "Phone not reachable directly; waiting for its hotspot...".into(),
                        ));
                    }
                }
            }
            ControlMsg::Reject { reason, .. } => {
                return Err(anyhow!("rejected by phone: {reason}"));
            }
            ControlMsg::Cancel { .. } => return Err(anyhow!("cancelled by the phone")),
            ControlMsg::Done {
                ok: false, message, ..
            } => return Err(anyhow!("phone reported: {message}")),
            _ => {}
        }
    }
}

/// Spawns a task that forwards byte-progress fractions to the UI.
fn forward_progress(ui_tx: &mpsc::UnboundedSender<UiEvent>) -> mpsc::UnboundedSender<f64> {
    let (ptx, mut prx) = mpsc::unbounded_channel::<f64>();
    let ui_tx = ui_tx.clone();
    tokio::spawn(async move {
        while let Some(p) = prx.recv().await {
            let _ = ui_tx.send(UiEvent::Progress(p));
        }
    });
    ptx
}

/// Linux -> Android. See the endpoint-ownership note in `protocol.rs`:
/// Android always owns the receiving endpoint here, so we never bind or
/// advertise a listener of our own, and we never guess whether a hotspot
/// join is needed -- Android's `HotspotInfo` tells us.
///
/// Whatever happens, the phone is told the outcome (`Done` / `Cancel`) and
/// the Wi-Fi connection is restored.
async fn do_send(
    ctrl: &mut ControlChannel,
    path: &Path,
    ui_tx: &mpsc::UnboundedSender<UiEvent>,
    mut cancel_rx: watch::Receiver<bool>,
) -> Result<()> {
    let _busy = crate::bluetooth::TransferGuard::new();
    let session_id = uuid::Uuid::new_v4().to_string();
    let mut guard = NetGuard::default();
    let result = send_session(ctrl, path, &session_id, ui_tx, &mut cancel_rx, &mut guard).await;
    guard.restore().await;

    match &result {
        Ok(()) => {
            ctrl.send(&ControlMsg::Done {
                session_id,
                ok: true,
                message: "ok".into(),
            })
            .await
            .ok();
            let _ = ui_tx.send(UiEvent::TransferFinished {
                ok: true,
                message: "Transfer complete".into(),
            });
        }
        Err(e) if is_cancelled(e) => {
            ctrl.send(&ControlMsg::Cancel { session_id }).await.ok();
        }
        Err(e) => {
            ctrl.send(&ControlMsg::Done {
                session_id,
                ok: false,
                message: e.to_string(),
            })
            .await
            .ok();
        }
    }
    result
}

async fn send_session(
    ctrl: &mut ControlChannel,
    path: &Path,
    session_id: &str,
    ui_tx: &mpsc::UnboundedSender<UiEvent>,
    cancel_rx: &mut watch::Receiver<bool>,
    guard: &mut NetGuard,
) -> Result<()> {
    let size = tokio::fs::metadata(path).await?.len();
    let _ = ui_tx.send(UiEvent::Status("Calculating checksum...".into()));
    let sha256 = tokio::select! {
        _ = cancel_rx.changed() => return Err(cancelled()),
        result = sha256_file(path) => result?,
    };
    let filename = path
        .file_name()
        .unwrap_or_default()
        .to_string_lossy()
        .to_string();

    let mut key = [0u8; 32];
    rand::thread_rng().fill_bytes(&mut key);

    // Hint for the phone: our address on the Wi-Fi network we are on right
    // now, so it can tell whether we already share a network.
    let hint = wifi::current_status()
        .await
        .ok()
        .and_then(|status| status.ip)
        .map(|ip| Endpoint {
            ip: ip.to_string(),
            port: TRANSFER_PORT,
        });

    let offer = ControlMsg::SendOffer {
        session_id: session_id.to_string(),
        filename,
        size,
        sha256,
        key,
        endpoint: hint,
    };
    let _ = ui_tx.send(UiEvent::Status("Sending offer...".into()));
    tokio::select! {
        _ = cancel_rx.changed() => return Err(cancelled()),
        result = ctrl.send(&offer) => {
            result.context("Bluetooth control channel closed while sending the offer")?
        }
    }

    let _ = ui_tx.send(UiEvent::Status("Waiting for phone to accept...".into()));
    let reply = tokio::select! {
        _ = cancel_rx.changed() => return Err(cancelled()),
        result = tokio::time::timeout(ACCEPT_REPLY_TIMEOUT, ctrl.recv_session(session_id)) => match result {
            Ok(msg) => msg?,
            Err(_) => return Err(anyhow!("the phone did not answer in time")),
        },
    };
    match reply {
        ControlMsg::Accept { .. } => {}
        ControlMsg::Reject { reason, .. } => return Err(anyhow!("rejected by phone: {reason}")),
        ControlMsg::Cancel { .. } => return Err(anyhow!("cancelled by the phone")),
        other => return Err(anyhow!("unexpected reply: {other:?}")),
    }

    let stream = connect_to_phone(ctrl, session_id, guard, ui_tx, cancel_rx).await?;

    let _ = ui_tx.send(UiEvent::Status("Transferring...".into()));
    let ptx = forward_progress(ui_tx);
    transfer::send_file(stream, key, path, ptx, cancel_rx.clone()).await
}

/// What a validated `ReceiveRequest` asks us to receive.
struct IncomingFile {
    session_id: String,
    filename: String,
    size: u64,
    sha256: String,
    key: [u8; 32],
    dest: PathBuf,
}

/// Android -> Linux. Android is pushing a file at us; `msg` is the
/// `ReceiveRequest` that triggered this. Linux now owns the endpoint it hands
/// back, and may first need to join Android's hotspot (Android remains the
/// hotspot owner in both directions -- Linux never stands up its own).
async fn handle_receive_request(
    ctrl: &mut ControlChannel,
    msg: ControlMsg,
    ui_tx: &mpsc::UnboundedSender<UiEvent>,
    mut cancel_rx: watch::Receiver<bool>,
) -> Result<()> {
    let ControlMsg::ReceiveRequest {
        session_id,
        filename,
        size,
        sha256,
        key,
        ssid,
        password,
        endpoint,
        ..
    } = msg
    else {
        return Err(anyhow!(
            "handle_receive_request called with a non-ReceiveRequest message"
        ));
    };
    let _busy = crate::bluetooth::TransferGuard::new();

    // Filenames are sanitized to a bare file name (no path components) to
    // prevent path traversal into arbitrary destinations, and a colliding
    // name is never silently overwritten.
    let Some(safe_name) = Path::new(&filename)
        .file_name()
        .filter(|name| !name.is_empty())
        .map(|name| name.to_string_lossy().to_string())
    else {
        ctrl.send(&ControlMsg::Reject {
            session_id,
            reason: "invalid filename".into(),
        })
        .await
        .ok();
        return Err(anyhow!("invalid filename in request"));
    };

    let ssid = ssid.filter(|s| !s.is_empty());
    let password = password.filter(|p| !p.is_empty());

    // Decide, before committing to anything, whether we can reach the phone:
    // either we are already on the hotspot it named, or (no credentials) we
    // share a subnet with the address it hinted. Otherwise ask for hotspot
    // credentials; the phone re-sends the request with them.
    let status = wifi::current_status().await.unwrap_or_default();
    let on_target = match ssid.as_deref() {
        Some(want) => {
            status.ip.is_some() && wifi::matches_registered_hotspot(&status, Some(want), None)
        }
        None => endpoint
            .as_ref()
            .is_some_and(|e| wifi::shares_subnet(&status, &e.ip)),
    };
    if ssid.is_none() && !on_target {
        ctrl.send(&ControlMsg::Reject {
            session_id,
            reason: REJECT_HOTSPOT_REQUIRED.into(),
        })
        .await
        .ok();
        let _ = ui_tx.send(UiEvent::Status(
            "Phone is not on this laptop's network; asked it for its hotspot details...".into(),
        ));
        return Ok(());
    }

    let dest_dir = settings::save_dir();
    tokio::fs::create_dir_all(&dest_dir).await?;
    let dest = unique_destination(&dest_dir, &safe_name).await;

    // MVP policy: auto-accept. A future version could prompt via the UI here.
    let accept_msg = ControlMsg::Accept {
        session_id: session_id.clone(),
    };

    tokio::select! {
        _ = cancel_rx.changed() => return Err(cancelled()),
        result = ctrl.send(&accept_msg) => result?,
    }

    let incoming = IncomingFile {
        session_id: session_id.clone(),
        filename: safe_name.clone(),
        size,
        sha256,
        key,
        dest,
    };
    let join = if on_target {
        None
    } else {
        ssid.as_deref().map(|s| (s, password.as_deref()))
    };

    let mut guard = NetGuard::default();
    let result = receive_session(ctrl, &incoming, join, ui_tx, &mut cancel_rx, &mut guard).await;
    guard.restore().await;

    match &result {
        Ok(()) => {
            ctrl.send(&ControlMsg::Done {
                session_id,
                ok: true,
                message: "ok".into(),
            })
            .await
            .ok();
            let _ = ui_tx.send(UiEvent::TransferFinished {
                ok: true,
                message: format!("Received {safe_name}"),
            });
        }
        Err(e) if is_cancelled(e) => {
            ctrl.send(&ControlMsg::Cancel { session_id }).await.ok();
        }
        Err(e) => {
            ctrl.send(&ControlMsg::Done {
                session_id,
                ok: false,
                message: e.to_string(),
            })
            .await
            .ok();
        }
    }
    result
}

async fn receive_session(
    ctrl: &mut ControlChannel,
    incoming: &IncomingFile,
    join: Option<(&str, Option<&str>)>,
    ui_tx: &mpsc::UnboundedSender<UiEvent>,
    cancel_rx: &mut watch::Receiver<bool>,
    guard: &mut NetGuard,
) -> Result<()> {
    if let Some((ssid, password)) = join {
        join_hotspot(ssid, password, guard, ui_tx, cancel_rx).await?;
    }

    let my_ip = wifi::current_status()
        .await?
        .ip
        .ok_or_else(|| anyhow!("no local IPv4 address available to receive on"))?;

    let listener = TcpListener::bind((my_ip, TRANSFER_PORT))
        .await
        .with_context(|| format!("failed to listen on {my_ip}:{TRANSFER_PORT}"))?;

    let ready = ControlMsg::ReceiveReady {
        session_id: incoming.session_id.clone(),
        endpoint: Endpoint {
            ip: my_ip.to_string(),
            port: TRANSFER_PORT,
        },
    };
    tokio::select! {
        _ = cancel_rx.changed() => return Err(cancelled()),
        result = ctrl.send(&ready) => result?,
    }

    let _ = ui_tx.send(UiEvent::Status(format!(
        "Receiving {}...",
        incoming.filename
    )));
    let ptx = forward_progress(ui_tx);
    transfer::accept_and_receive_file(
        listener,
        incoming.key,
        incoming.size,
        &incoming.sha256,
        &incoming.dest,
        ptx,
        cancel_rx.clone(),
        PHONE_CONNECT_TIMEOUT,
    )
    .await
}
