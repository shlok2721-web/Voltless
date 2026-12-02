use crate::bluetooth::BtControl;
use crate::protocol::{ControlMsg, Endpoint};
use crate::{keyring, transfer, wifi};
use anyhow::{anyhow, Result};
use bluer::rfcomm::Stream as RfcommStream;
use bluer::Address;
use rand::RngCore;
use sha2::{Digest, Sha256};
use std::collections::VecDeque;
use std::path::{Path, PathBuf};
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

/// Fixed local port used for both the fast-path listener and the fallback
/// hotspot listener. One Android device at a time, so a fixed port is fine.
const TRANSFER_PORT: u16 = 51117;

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
        if let Ok(addr) = bt.find_paired_device().await {
            device_addr = Some(addr);
            let _ = keyring::save_device(&addr.to_string(), "Paired phone").await;
        }
    }
    let _ = ui_tx.send(match device_addr {
        Some(a) => UiEvent::DeviceStatus(format!("Paired: {a}")),
        None => UiEvent::DeviceStatus("No paired device found".into()),
    });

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
                        let (ctx, crx) = watch::channel(false);
                        let send = do_send(&mut bt, addr, &path, &ui_tx, crx);
                        tokio::pin!(send);

                        let result = loop {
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
                        };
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
                        if let Some(addr) = device_addr {
                            match bt.connect(addr).await {
                                Ok(_) => { let _ = ui_tx.send(UiEvent::DeviceStatus(format!("Connected: {addr}"))); }
                                Err(e) => { let _ = ui_tx.send(UiEvent::DeviceStatus(format!("Reconnect failed: {e}"))); }
                            }
                        }
                    }
                    AppCommand::Forget => {
                        let _ = keyring::forget_device().await;
                        device_addr = None;
                        let _ = ui_tx.send(UiEvent::DeviceStatus("No paired device".into()));
                    }
                }
            }

            // Android-initiated connection: either it is pushing a file to us
            // (SendOffer) or asking to pull one (ReceiveRequest). This keeps
            // the Linux side able to both send and receive, per spec, even
            // though the UI's primary affordance is sending.
            incoming = bt.accept_incoming() => {
                match incoming {
                    Ok(stream) => {
                        let (ctx, crx) = watch::channel(false);
                        let incoming = handle_incoming(stream, &ui_tx, crx);
                        tokio::pin!(incoming);

                        let result = loop {
                            tokio::select! {
                                result = &mut incoming => break result,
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
                        };
                        if let Err(e) = result {
                            let _ = ui_tx.send(UiEvent::TransferFinished {
                                ok: false,
                                message: e.to_string(),
                            });
                        }
                    }
                    Err(e) => {
                        let _ = ui_tx.send(UiEvent::Status(format!("Bluetooth listener error: {e}")));
                    }
                }
            }
        }
    }
}

/// Wraps the RFCOMM stream's read half in a BufReader that we keep alive for
/// the whole control-channel lifetime, so a single buffered read can never
/// silently swallow bytes belonging to the next JSON line (a bug you'd hit
/// by constructing a fresh BufReader per call).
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

async fn do_send(
    bt: &mut BtControl,
    addr: Address,
    path: &Path,
    ui_tx: &mpsc::UnboundedSender<UiEvent>,
    mut cancel_rx: watch::Receiver<bool>,
) -> Result<()> {
    let _ = ui_tx.send(UiEvent::Status("Connecting over Bluetooth...".into()));
    let raw_stream = tokio::select! {
        _ = cancel_rx.changed() => return Err(anyhow!("transfer cancelled")),
        result = bt.connect(addr) => result?,
    };
    let mut ctrl = ControlChannel::new(raw_stream);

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

    // Fast-path check: are we already network-reachable?
    let my_ip = wifi::current_default_iface_ip().await.ok().flatten();
    let listener = TcpListener::bind(("0.0.0.0", TRANSFER_PORT)).await?;

    let offer = ControlMsg::SendOffer {
        session_id: session_id.clone(),
        filename,
        size,
        sha256: sha256.clone(),
        endpoint: Endpoint {
            ip: my_ip.map(|ip| ip.to_string()),
            port: TRANSFER_PORT,
        },
        key,
    };
    tokio::select! {
        _ = cancel_rx.changed() => return Err(anyhow!("transfer cancelled")),
        result = ctrl.send(&offer) => result?,
    }

    let _ = ui_tx.send(UiEvent::Status("Waiting for phone to accept...".into()));
    let reply = tokio::select! {
        _ = cancel_rx.changed() => return Err(anyhow!("transfer cancelled")),
        result = ctrl.recv() => result?,
    };
    match reply {
        ControlMsg::Accept { .. } => {}
        ControlMsg::Reject { reason, .. } => return Err(anyhow!("rejected by phone: {reason}")),
        other => return Err(anyhow!("unexpected reply: {other:?}")),
    }

    // Race: either the phone connects straight to our existing IP (fast
    // path), or it couldn't and tells us about its hotspot instead
    // (fallback). Whichever happens first tells us which path we're on.
    let (stream, hotspot_ssid, restore_to) = tokio::select! {
        _ = cancel_rx.changed() => return Err(anyhow!("transfer cancelled")),
        accepted = listener.accept() => {
            let (s, _) = accepted?;
            (s, None, None)
        }
        msg = ctrl.recv() => {
            match msg? {
                ControlMsg::HotspotInfo { ssid, password, endpoint, .. } => {
                    let _ = ui_tx.send(UiEvent::Status(format!("Joining hotspot {ssid}...")));
                    let restore = wifi::snapshot_active_connection().await.ok().flatten();
                    tokio::select! {
                        _ = cancel_rx.changed() => return Err(anyhow!("transfer cancelled")),
                        result = wifi::connect_to_hotspot(&ssid, &password) => result?,
                    }
                    let ip = endpoint.ip.ok_or_else(|| anyhow!("hotspot info missing IP"))?;
                    let s = tokio::select! {
                        _ = cancel_rx.changed() => return Err(anyhow!("transfer cancelled")),
                        result = TcpStream::connect((ip.as_str(), endpoint.port)) => result?,
                    };
                    (s, Some(ssid), restore)
                }
                other => return Err(anyhow!("unexpected message while waiting for connection: {other:?}")),
            }
        }
    };

    let _ = ui_tx.send(UiEvent::Status("Transferring...".into()));
    let (ptx, mut prx) = mpsc::unbounded_channel();
    let ui_tx2 = ui_tx.clone();
    tokio::spawn(async move {
        while let Some(p) = prx.recv().await {
            let _ = ui_tx2.send(UiEvent::Progress(p));
        }
    });

    let result = transfer::send_file(stream, key, path, ptx, cancel_rx).await;

    if let Some(ssid) = hotspot_ssid {
        wifi::disconnect_hotspot(&ssid).await.ok();
        if let Some(name) = restore_to {
            wifi::restore_connection(&name).await.ok();
        }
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

/// Handles a connection the phone initiated. Currently only implements the
/// phone-pushes-a-file case (SendOffer); ReceiveRequest (phone pulling a
/// file from Linux without the user picking it via this app's own UI) is
/// intentionally left as a protocol stub for the future Android client to
/// drive once there's a matching "pick a file to share back" affordance.
async fn handle_incoming(
    raw_stream: RfcommStream,
    ui_tx: &mpsc::UnboundedSender<UiEvent>,
    mut cancel_rx: watch::Receiver<bool>,
) -> Result<()> {
    let mut ctrl = ControlChannel::new(raw_stream);

    let message = tokio::select! {
        _ = cancel_rx.changed() => return Err(anyhow!("transfer cancelled")),
        result = ctrl.recv() => result?,
    };
    match message {
        ControlMsg::SendOffer {
            session_id,
            filename,
            size,
            sha256,
            endpoint,
            key,
        } => {
            // MVP policy: auto-accept into the user's Downloads folder.
            // Filenames are sanitized to a bare file name (no path
            // components) to prevent path traversal into arbitrary
            // destinations.
            let safe_name = Path::new(&filename)
                .file_name()
                .filter(|name| !name.is_empty())
                .ok_or_else(|| anyhow!("invalid filename in offer"))?
                .to_string_lossy()
                .to_string();
            let dest_dir = dirs_next_downloads();
            tokio::fs::create_dir_all(&dest_dir).await?;
            let dest = dest_dir.join(safe_name);

            let accept = ControlMsg::Accept {
                session_id: session_id.clone(),
            };
            tokio::select! {
                _ = cancel_rx.changed() => return Err(anyhow!("transfer cancelled")),
                result = ctrl.send(&accept) => result?,
            }

            let _ = ui_tx.send(UiEvent::Status(format!("Receiving {filename}...")));

            // Try the fast path: connect straight to the sender's endpoint.
            let stream = if let Some(ip) = endpoint.ip.clone() {
                tokio::select! {
                    _ = cancel_rx.changed() => return Err(anyhow!("transfer cancelled")),
                    result = TcpStream::connect((ip.as_str(), endpoint.port)) => result.ok(),
                }
            } else {
                None
            };

            let stream = match stream {
                Some(s) => s,
                None => {
                    return Err(anyhow!(
                        "sender was not directly reachable; hotspot fallback for \
                         inbound transfers is implemented on the Android side \
                         and not exercised by this Linux-only milestone"
                    ));
                }
            };

            let (ptx, mut prx) = mpsc::unbounded_channel();
            let ui_tx2 = ui_tx.clone();
            tokio::spawn(async move {
                while let Some(p) = prx.recv().await {
                    let _ = ui_tx2.send(UiEvent::Progress(p));
                }
            });

            let result =
                transfer::receive_file(stream, key, size, &sha256, &dest, ptx, cancel_rx).await;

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
        other => Err(anyhow!("unexpected unsolicited message: {other:?}")),
    }
}

fn dirs_next_downloads() -> PathBuf {
    std::env::var_os("HOME")
        .map(|h| PathBuf::from(h).join("Downloads"))
        .unwrap_or_else(|| PathBuf::from("."))
}
