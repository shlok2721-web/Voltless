use crate::bluetooth::BtControl;
use crate::protocol::{ControlMsg, Endpoint, REJECT_HOTSPOT_REQUIRED};
use crate::{keyring, transfer, wifi};
use anyhow::{anyhow, Context, Result};
use bluer::rfcomm::Stream as RfcommStream;
use bluer::Address;
use rand::RngCore;
use sha2::{Digest, Sha256};
use std::collections::VecDeque;
use std::future::Future;
use std::path::{Path, PathBuf};
use std::time::Duration;
use tokio::io::{AsyncBufReadExt, AsyncReadExt, AsyncWriteExt, BufReader};
use tokio::net::{TcpListener, TcpStream};
use tokio::sync::{mpsc, watch};

pub enum AppCommand {
    SendFile(PathBuf),
    CancelTransfer,
    Reconnect,
    Forget,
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

    let mut device_addr: Option<Address> = match keyring::load_device().await {
        Ok(Some((mac, _name))) => mac.parse().ok(),
        _ => None,
    };

    if device_addr.is_none() {
        // Bootstrap only. We never auto-pick "the first paired device" once
        // something is registered -- but with nothing registered yet and
        // exactly one bonded phone, that's an unambiguous default. With
        // zero or several bonded devices we can't guess, so we just report
        // the situation; the user resolves it by pairing only the one
        // phone they intend to use (a dedicated device-picker dialog is a
        // reasonable follow-up, not included here).
        match bt.list_paired_devices().await {
            Ok(devices) if devices.len() == 1 => {
                let dev = &devices[0];
                device_addr = Some(dev.address);
                let _ = keyring::save_device(&dev.address.to_string(), &dev.name).await;
            }
            Ok(devices) if devices.len() > 1 => {
                let _ = ui_tx.send(UiEvent::Status(
                    "Multiple paired devices found; unpair all but your phone, then Reconnect"
                        .into(),
                ));
            }
            _ => {}
        }
    }

    let _ = ui_tx.send(match device_addr {
        Some(a) => UiEvent::DeviceStatus(format!("Registered: {a}")),
        None => UiEvent::DeviceStatus("No paired device found".into()),
    });

    let mut link: Option<ControlChannel> = None;

    // Try to come up already connected rather than waiting passively for
    // the first SendFile or incoming request.
    if let Some(addr) = device_addr {
        if let Err(e) = ensure_link(&mut bt, addr, &mut link, &ui_tx).await {
            let _ = ui_tx.send(UiEvent::DeviceStatus(format!("Not connected: {e}")));
        }
    }

    let mut pending_commands = VecDeque::new();

    loop {
        tokio::select! {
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
                        let Some(addr) = device_addr else {
                            let _ = ui_tx.send(UiEvent::Status("No paired device".into()));
                            let _ = ui_tx.send(UiEvent::TransferFinished {
                                ok: false,
                                message: "No paired device".into(),
                            });
                            continue;
                        };
                        if let Err(e) = ensure_link(&mut bt, addr, &mut link, &ui_tx).await {
                            let _ = ui_tx.send(UiEvent::TransferFinished {
                                ok: false,
                                message: format!("Bluetooth connection failed: {e}"),
                            });
                            continue;
                        }
                        // Take the channel out of `link` so the transfer
                        // borrows an owned local instead of `link` itself,
                        // which lets us put it back (or drop it) afterwards.
                        let mut ctrl = link.take().expect("ensure_link just populated it");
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
                        let Some(addr) = device_addr else {
                            let _ = ui_tx.send(UiEvent::DeviceStatus("No paired device".into()));
                            continue;
                        };
                        link = None;
                        if let Err(e) = ensure_link(&mut bt, addr, &mut link, &ui_tx).await {
                            let _ = ui_tx.send(UiEvent::DeviceStatus(format!("Reconnect failed: {e}")));
                        }
                    }
                    AppCommand::Forget => {
                        let _ = keyring::forget_device().await;
                        device_addr = None;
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
                        let peer_ok = match (stream.peer_addr(), device_addr) {
                            (Ok(peer), Some(registered)) => peer.addr == registered,
                            (Ok(_), None) => true, // nothing registered yet; let bootstrap/Settings sort it out
                            (Err(_), _) => false,
                        };
                        if peer_ok {
                            link = Some(ControlChannel::new(stream));
                            let _ = ui_tx.send(UiEvent::DeviceStatus("Connected".into()));
                        } else {
                            let _ = ui_tx.send(UiEvent::Status(
                                "Rejected a Bluetooth connection from a device other than the registered phone".into(),
                            ));
                        }
                    }
                    Err(e) => {
                        let _ = ui_tx.send(UiEvent::Status(format!("Bluetooth listener error: {e}")));
                        // Never spin if the profile handle is gone for good.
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
                    Ok(other) => {
                        eprintln!(
                            "voltless: ignored unexpected control message for session {}",
                            other.session_id()
                        );
                    }
                    Err(e) => {
                        link = None;
                        let _ = ui_tx.send(UiEvent::DeviceStatus(format!("Disconnected: {e}")));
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

/// Connects (if not already connected) to the registered device and stores
/// the resulting persistent control channel in `link`. A no-op if `link` is
/// already populated, so callers can call this freely before every
/// operation without tearing down a healthy connection.
async fn ensure_link(
    bt: &mut BtControl,
    addr: Address,
    link: &mut Option<ControlChannel>,
    ui_tx: &mpsc::UnboundedSender<UiEvent>,
) -> Result<()> {
    if link.is_some() {
        return Ok(());
    }
    let _ = ui_tx.send(UiEvent::Status("Connecting over Bluetooth...".into()));
    let stream = bt.connect(addr).await?;
    *link = Some(ControlChannel::new(stream));
    let _ = ui_tx.send(UiEvent::DeviceStatus(format!("Connected: {addr}")));
    Ok(())
}

/// Best-effort classification of "was that error the control channel
/// dying" (worth dropping `link` and reconnecting next time) versus some
/// unrelated failure (Wi-Fi, file I/O, user cancellation) where the
/// Bluetooth link itself is presumably still fine.
fn is_link_broken(e: &anyhow::Error) -> bool {
    let msg = e.to_string();
    msg.contains("Bluetooth control channel closed")
        || msg.contains("Broken pipe")
        || msg.contains("Connection reset")
        || msg.contains("not connected")
        || msg.contains("connect control profile")
}

/// Wraps the RFCOMM stream's read half in a BufReader that we keep alive
/// for the whole control-channel lifetime (spanning many transfers), so a
/// single buffered read can never silently swallow bytes belonging to the
/// next JSON line.
struct ControlChannel {
    reader: BufReader<tokio::io::ReadHalf<RfcommStream>>,
    writer: tokio::io::WriteHalf<RfcommStream>,
    /// Bytes of a line that has been started but not finished. Kept in the
    /// struct (not a local) so `recv` is cancellation-safe: if it is dropped
    /// by a `select!` mid-line, the next call resumes the same line.
    line: Vec<u8>,
}

impl ControlChannel {
    fn new(stream: RfcommStream) -> Self {
        let (read_half, writer) = tokio::io::split(stream);
        Self {
            reader: BufReader::new(read_half),
            writer,
            line: Vec::new(),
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
            if n == 0 || self.line.last() != Some(&b'\n') {
                self.line.clear();
                return Err(anyhow!("Bluetooth control channel closed"));
            }
            let raw = std::mem::take(&mut self.line);
            let text = String::from_utf8_lossy(&raw);
            let trimmed = text.trim();
            if trimmed.is_empty() {
                continue;
            }
            match serde_json::from_str::<ControlMsg>(trimmed) {
                Ok(msg) => return Ok(msg),
                Err(e) => eprintln!("voltless: ignoring malformed control message: {e}"),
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
    loop {
        let msg = tokio::select! {
            _ = cancel_rx.changed() => return Err(cancelled()),
            result = tokio::time::timeout_at(deadline, ctrl.recv_session(session_id)) => match result {
                Ok(msg) => msg?,
                Err(_) => return Err(anyhow!("timed out waiting for the phone's network details")),
            },
        };
        match msg {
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
                    if let Some(stream) = try_connect(&endpoint, CONNECT_TIMEOUT, cancel_rx).await?
                    {
                        return Ok(stream);
                    }
                }

                match ssid {
                    Some(ssid) => {
                        join_hotspot(&ssid, password.as_deref(), guard, ui_tx, cancel_rx).await?;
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
    let session_id = uuid::Uuid::new_v4().to_string();
    let mut guard = NetGuard::default();
    let result = send_session(
        ctrl,
        path,
        &session_id,
        ui_tx,
        &mut cancel_rx,
        &mut guard,
    )
    .await;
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

    let dest_dir = dirs_next_downloads();
    tokio::fs::create_dir_all(&dest_dir).await?;
    let dest = unique_destination(&dest_dir, &safe_name).await;

    // MVP policy: auto-accept. A future version could prompt via the UI here.
    tokio::select! {
        _ = cancel_rx.changed() => return Err(cancelled()),
        result = ctrl.send(&ControlMsg::Accept { session_id: session_id.clone() }) => result?,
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

fn dirs_next_downloads() -> PathBuf {
    std::env::var_os("HOME")
        .map(|h| PathBuf::from(h).join("Downloads"))
        .unwrap_or_else(|| PathBuf::from("."))
}
