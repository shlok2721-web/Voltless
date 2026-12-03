use crate::bluetooth::BtControl;
use crate::protocol::{ControlMsg, Endpoint};
use crate::{keyring, transfer, wifi};
use anyhow::{anyhow, Context, Result};
use bluer::rfcomm::Stream as RfcommStream;
use bluer::Address;
use rand::RngCore;
use sha2::{Digest, Sha256};
use std::collections::VecDeque;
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
/// at a time, so a fixed port is fine.
const TRANSFER_PORT: u16 = 51117;

/// How long we'll wait for a TCP probe before deciding an endpoint isn't
/// reachable yet.
const REACHABILITY_TIMEOUT: Duration = Duration::from_secs(4);

/// How long we'll wait for NetworkManager to hand us an IP address after
/// joining a hotspot.
const HOTSPOT_JOIN_TIMEOUT: Duration = Duration::from_secs(25);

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
                            continue;
                        };
                        if let Err(e) = ensure_link(&mut bt, addr, &mut link, &ui_tx).await {
                            let _ = ui_tx.send(UiEvent::TransferFinished {
                                ok: false,
                                message: format!("Bluetooth connection failed: {e}"),
                            });
                            continue;
                        }
                        // Take the channel out of `link` so `do_send` borrows
                        // an owned local instead of `link` itself -- `link`
                        // would otherwise stay borrowed for as long as `send`
                        // (pinned, and alive across the whole inner loop
                        // below) exists, which would stop us reassigning
                        // `link` afterward.
                        let mut ctrl = link.take().expect("ensure_link just populated it");
                        let (ctx, crx) = watch::channel(false);

                        // Scoped in its own block so the pinned future (and
                        // its borrow of `ctrl`) is fully dropped by the time
                        // this block ends -- a `Future`'s `Drop` impl could
                        // in principle still touch what it borrowed, so the
                        // borrow checker conservatively extends the borrow
                        // to the future's drop point, not just its last
                        // `.await`. Without this block, `ctrl` couldn't be
                        // used again right below to put it back into `link`.
                        let result = {
                            let send = do_send(&mut ctrl, &path, &ui_tx, crx);
                            tokio::pin!(send);
                            loop {
                                tokio::select! {
                                    result = &mut send => break result,
                                    command = cmd_rx.recv() => match command {
                                        Some(AppCommand::CancelTransfer) => {
                                            let _ = ctx.send(true);
                                        }
                                        Some(command) => pending_commands.push_back(command),
                                        None => {
                                            let _ = ctx.send(true);
                                            break Err(anyhow!("command channel closed"));
                                        }
                                    }
                                }
                            }
                        };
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

            // Only listened for while we have no persistent connection yet
            // -- once `link` is established we read further messages off
            // it directly (see the `msg` branch below) instead of treating
            // every message as a brand new RFCOMM socket.
            incoming = bt.accept_incoming(), if link.is_none() => {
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
                    }
                }
            }

            // New, unsolicited messages on an already-established
            // connection -- today that's only ever Android pushing a file
            // at us (`ReceiveRequest`); anything else here is unexpected
            // and logged, not acted on.
            msg = async {
                match &mut link {
                    Some(ctrl) => ctrl.recv().await,
                    None => std::future::pending::<Result<ControlMsg>>().await,
                }
            }, if link.is_some() => {
                match msg {
                    Ok(m @ ControlMsg::ReceiveRequest { .. }) => {
                        // Same reasoning as the SendFile branch above: take
                        // the channel out of `link` so it's an owned local
                        // for the duration of the borrow, instead of
                        // keeping `link` itself borrowed for as long as
                        // `recv_fut` lives.
                        let mut ctrl = link.take().expect("link is Some in this branch");
                        let (ctx, crx) = watch::channel(false);

                        // See the matching comment in the SendFile branch
                        // above: scoping this in its own block ensures the
                        // pinned future (and its borrow of `ctrl`) is fully
                        // dropped before `ctrl` is used again below.
                        let result = {
                            let recv_fut = handle_receive_request(&mut ctrl, m, &ui_tx, crx);
                            tokio::pin!(recv_fut);
                            loop {
                                tokio::select! {
                                    result = &mut recv_fut => break result,
                                    command = cmd_rx.recv() => match command {
                                        Some(AppCommand::CancelTransfer) => {
                                            let _ = ctx.send(true);
                                        }
                                        Some(command) => pending_commands.push_back(command),
                                        None => {
                                            let _ = ctx.send(true);
                                            break Err(anyhow!("command channel closed"));
                                        }
                                    }
                                }
                            }
                        };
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
                    Ok(other) => {
                        let _ = ui_tx.send(UiEvent::Status(format!(
                            "Ignored unexpected message for session {}",
                            other.session_id()
                        )));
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
        || msg.contains("connect control profile")
}

/// Wraps the RFCOMM stream's read half in a BufReader that we keep alive
/// for the whole control-channel lifetime (now spanning many transfers, not
/// just one), so a single buffered read can never silently swallow bytes
/// belonging to the next JSON line.
struct ControlChannel {
    reader: BufReader<tokio::io::ReadHalf<RfcommStream>>,
    writer: tokio::io::WriteHalf<RfcommStream>,
}

impl ControlChannel {
    fn new(stream: RfcommStream) -> Self {
        let (read_half, writer) = tokio::io::split(stream);
        Self {
            reader: BufReader::new(read_half),
            writer,
        }
    }

    async fn send(&mut self, msg: &ControlMsg) -> Result<()> {
        let mut json = serde_json::to_vec(msg)?;
        json.push(b'\n');
        self.writer.write_all(&json).await?;
        Ok(())
    }

    async fn recv(&mut self) -> Result<ControlMsg> {
        let mut line = String::new();
        let n = self.reader.read_line(&mut line).await?;
        if n == 0 {
            return Err(anyhow!("Bluetooth control channel closed"));
        }
        Ok(serde_json::from_str(line.trim())?)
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
    // We give up trying to find a free name; `receive_file`'s `create_new`
    // still refuses to silently overwrite whatever's there.
    dir.join(filename)
}

/// Linux -> Android. See the endpoint-ownership note in `protocol.rs`:
/// Android always owns the receiving endpoint here, so we never bind or
/// advertise a listener of our own, and we never guess whether a hotspot
/// join is needed -- Android's `HotspotInfo` reply tells us.
async fn do_send(
    ctrl: &mut ControlChannel,
    path: &Path,
    ui_tx: &mpsc::UnboundedSender<UiEvent>,
    mut cancel_rx: watch::Receiver<bool>,
) -> Result<()> {
    let size = tokio::fs::metadata(path).await?.len();
    let sha256 = tokio::select! {
        _ = cancel_rx.changed() => return Err(anyhow!("transfer cancelled")),
        result = sha256_file(path) => result?,
    };
    let filename = path
        .file_name()
        .unwrap_or_default()
        .to_string_lossy()
        .to_string();

    let session_id = uuid::Uuid::new_v4().to_string();
    let mut key = [0u8; 32];
    rand::thread_rng().fill_bytes(&mut key);

    let offer = ControlMsg::SendOffer {
        session_id: session_id.clone(),
        filename,
        size,
        sha256,
        key,
    };
    let _ = ui_tx.send(UiEvent::Status("Sending offer...".into()));
    tokio::select! {
        _ = cancel_rx.changed() => return Err(anyhow!("transfer cancelled")),
        result = ctrl.send(&offer) => result?,
    }

    let _ = ui_tx.send(UiEvent::Status("Waiting for phone to accept...".into()));
    let reply = tokio::select! {
        _ = cancel_rx.changed() => return Err(anyhow!("transfer cancelled")),
        result = ctrl.recv() => result?,
    };
    match &reply {
        ControlMsg::Accept { session_id: sid } if *sid == session_id => {}
        ControlMsg::Reject { reason, .. } => return Err(anyhow!("rejected by phone: {reason}")),
        other => return Err(anyhow!("unexpected reply: {other:?}")),
    }

    // Android always replies with its own receiving endpoint next, whether
    // or not it had to stand up a fresh hotspot for it.
    let hotspot_msg = tokio::select! {
        _ = cancel_rx.changed() => return Err(anyhow!("transfer cancelled")),
        result = ctrl.recv() => result?,
    };
    let (ssid, password, endpoint) = match hotspot_msg {
        ControlMsg::HotspotInfo {
            session_id: sid,
            ssid,
            password,
            endpoint,
            ..
        } if sid == session_id => (ssid, password, endpoint),
        other => {
            return Err(anyhow!(
                "unexpected message while waiting for hotspot info: {other:?}"
            ))
        }
    };

    let mut joined_new_profile: Option<String> = None;
    let mut snapshot: Option<wifi::NetworkSnapshot> = None;

    let already_reachable =
        wifi::endpoint_reachable(&endpoint.ip, endpoint.port, REACHABILITY_TIMEOUT).await;

    if !already_reachable {
        match (ssid, password) {
            (Some(ssid), Some(password)) => {
                let _ = ui_tx.send(UiEvent::Status(format!("Joining {ssid}...")));
                snapshot = wifi::snapshot().await.ok();
                if !wifi::radio_enabled().await.unwrap_or(true) {
                    tokio::select! {
                        _ = cancel_rx.changed() => return Err(anyhow!("transfer cancelled")),
                        result = wifi::enable_radio() => result?,
                    }
                }
                let created = tokio::select! {
                    _ = cancel_rx.changed() => return Err(anyhow!("transfer cancelled")),
                    result = wifi::connect_to_hotspot(&ssid, &password) => result?,
                };
                if created {
                    joined_new_profile = Some(ssid);
                }
                tokio::select! {
                    _ = cancel_rx.changed() => return Err(anyhow!("transfer cancelled")),
                    result = wifi::wait_until_connected(HOTSPOT_JOIN_TIMEOUT) => { result?; }
                }
            }
            _ => {
                return Err(anyhow!(
                    "phone's endpoint {}:{} is not reachable and no hotspot credentials were provided",
                    endpoint.ip,
                    endpoint.port
                ));
            }
        }
    }

    if !wifi::endpoint_reachable(&endpoint.ip, endpoint.port, REACHABILITY_TIMEOUT).await {
        if let Some(snap) = &snapshot {
            wifi::restore(snap, joined_new_profile.as_deref())
                .await
                .ok();
        }
        return Err(anyhow!(
            "phone's receiving endpoint {}:{} is still not reachable",
            endpoint.ip,
            endpoint.port
        ));
    }

    let _ = ui_tx.send(UiEvent::Status("Transferring...".into()));
    let stream = tokio::select! {
        _ = cancel_rx.changed() => return Err(anyhow!("transfer cancelled")),
        result = TcpStream::connect((endpoint.ip.as_str(), endpoint.port)) => result
            .with_context(|| format!("failed to connect to {}:{}", endpoint.ip, endpoint.port))?,
    };

    let (ptx, mut prx) = mpsc::unbounded_channel();
    let ui_tx2 = ui_tx.clone();
    tokio::spawn(async move {
        while let Some(p) = prx.recv().await {
            let _ = ui_tx2.send(UiEvent::Progress(p));
        }
    });

    let result = transfer::send_file(stream, key, path, ptx, cancel_rx).await;

    if let Some(snap) = snapshot {
        wifi::restore(&snap, joined_new_profile.as_deref())
            .await
            .ok();
    }

    match result {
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
            Ok(())
        }
        Err(e) => {
            ctrl.send(&ControlMsg::Done {
                session_id,
                ok: false,
                message: e.to_string(),
            })
            .await
            .ok();
            Err(e)
        }
    }
}

/// Android -> Linux. Android is pushing a file at us; `msg` is the
/// `ReceiveRequest` that triggered this. Mirrors `do_send`'s shape, but
/// Linux now owns the endpoint it hands back, and may first need to join
/// Android's hotspot (Android remains the hotspot owner in both
/// directions -- Linux never stands up its own).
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
    let safe_name = Path::new(&filename)
        .file_name()
        .filter(|name| !name.is_empty())
        .ok_or_else(|| anyhow!("invalid filename in request"))?
        .to_string_lossy()
        .to_string();
    let dest_dir = dirs_next_downloads();
    tokio::fs::create_dir_all(&dest_dir).await?;
    let dest = unique_destination(&dest_dir, &safe_name).await;

    // MVP policy: auto-accept (matches the original Linux-receiving
    // behaviour). A future version could prompt via the UI here instead.
    let accept = ControlMsg::Accept {
        session_id: session_id.clone(),
    };
    tokio::select! {
        _ = cancel_rx.changed() => return Err(anyhow!("transfer cancelled")),
        result = ctrl.send(&accept) => result?,
    }

    let mut joined_new_profile: Option<String> = None;
    let mut snapshot: Option<wifi::NetworkSnapshot> = None;

    let status = wifi::current_status().await.unwrap_or_default();
    let already_on_target =
        status.ip.is_some() && wifi::matches_registered_hotspot(&status, ssid.as_deref(), None);

    if !already_on_target {
        match (ssid, password) {
            (Some(ssid), Some(password)) => {
                let _ = ui_tx.send(UiEvent::Status(format!("Joining {ssid}...")));
                snapshot = wifi::snapshot().await.ok();
                if !wifi::radio_enabled().await.unwrap_or(true) {
                    tokio::select! {
                        _ = cancel_rx.changed() => return Err(anyhow!("transfer cancelled")),
                        result = wifi::enable_radio() => result?,
                    }
                }
                let created = tokio::select! {
                    _ = cancel_rx.changed() => return Err(anyhow!("transfer cancelled")),
                    result = wifi::connect_to_hotspot(&ssid, &password) => result?,
                };
                if created {
                    joined_new_profile = Some(ssid);
                }
                tokio::select! {
                    _ = cancel_rx.changed() => return Err(anyhow!("transfer cancelled")),
                    result = wifi::wait_until_connected(HOTSPOT_JOIN_TIMEOUT) => { result?; }
                }
            }
            _ => {
                return Err(anyhow!(
                    "not connected to the phone's network and no hotspot credentials were offered"
                ));
            }
        }
    }

    let my_status = wifi::current_status().await?;
    let my_ip = my_status
        .ip
        .ok_or_else(|| anyhow!("no local IPv4 address available to receive on"))?;

    let listener = TcpListener::bind((my_ip, TRANSFER_PORT))
        .await
        .with_context(|| format!("failed to listen on {my_ip}:{TRANSFER_PORT}"))?;

    let ready = ControlMsg::ReceiveReady {
        session_id: session_id.clone(),
        endpoint: Endpoint {
            ip: my_ip.to_string(),
            port: TRANSFER_PORT,
        },
    };
    tokio::select! {
        _ = cancel_rx.changed() => return Err(anyhow!("transfer cancelled")),
        result = ctrl.send(&ready) => result?,
    }

    let _ = ui_tx.send(UiEvent::Status(format!("Receiving {filename}...")));
    let (stream, _) = tokio::select! {
        _ = cancel_rx.changed() => return Err(anyhow!("transfer cancelled")),
        result = listener.accept() => result?,
    };

    let (ptx, mut prx) = mpsc::unbounded_channel();
    let ui_tx2 = ui_tx.clone();
    tokio::spawn(async move {
        while let Some(p) = prx.recv().await {
            let _ = ui_tx2.send(UiEvent::Progress(p));
        }
    });

    let result = transfer::receive_file(stream, key, size, &sha256, &dest, ptx, cancel_rx).await;

    if let Some(snap) = snapshot {
        wifi::restore(&snap, joined_new_profile.as_deref())
            .await
            .ok();
    }

    match result {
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
                message: format!("Received {filename}"),
            });
            Ok(())
        }
        Err(e) => {
            ctrl.send(&ControlMsg::Done {
                session_id,
                ok: false,
                message: e.to_string(),
            })
            .await
            .ok();
            Err(e)
        }
    }
}

fn dirs_next_downloads() -> PathBuf {
    std::env::var_os("HOME")
        .map(|h| PathBuf::from(h).join("Downloads"))
        .unwrap_or_else(|| PathBuf::from("."))
}
