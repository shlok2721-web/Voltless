//! Clipboard sync over a dedicated Bluetooth RFCOMM link.
//!
//! This is deliberately NOT part of the file-transfer control channel
//! (`controller.rs`). That channel prefers Wi-Fi and is busy during
//! transfers; the clipboard gets its own RFCOMM service (`CLIP_UUID`), so it
//! always travels over Bluetooth, never over Wi-Fi or the hotspot, and a big
//! image can never delay a file-transfer handshake.
//!
//! Wire format: newline-delimited JSON (same externally tagged serde style as
//! `protocol::ControlMsg`), mirrored by `ClipProtocol.kt` on Android:
//!
//! ```text
//! ClipHello { device_id, name, version }            both sides, first message
//! ClipMeta  { id, kind, mime, size, sha256, chunks, auto }
//! ClipChunk { id, seq, data(base64) }               `chunks` of them, in order
//! ClipAck   { id, ok, message }                     receiver -> sender
//! ```
//!
//! Limits: text up to [`MAX_TEXT_BYTES`] (200 KB), images up to
//! [`MAX_IMAGE_BYTES`]. Video and arbitrary files are not supported; the UI
//! layer (`clipsync.rs`) turns a single small text file into plain text.
//!
//! Either side may open the connection. Several links can briefly coexist
//! (both sides dialled at once); every link is read, sends go out on the
//! newest one, so nothing is lost and nothing flaps.

use anyhow::{anyhow, bail, Context, Result};
use bluer::rfcomm::{Profile, ProfileHandle, Stream as RfcommStream};
use bluer::{Adapter, Address, Session};
use futures::StreamExt;
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::time::{Duration, Instant};
use tokio::io::{AsyncBufReadExt, AsyncWriteExt, BufReader, ReadHalf, WriteHalf};
use tokio::sync::{mpsc, oneshot, Mutex};
use uuid::Uuid;

/// RFCOMM service UUID of the clipboard channel. Must equal
/// `ClipWire.SERVICE_UUID` on Android.
pub const CLIP_UUID: Uuid = Uuid::from_u128(0x7b1a9b5c_2b7e_4b9b_9b1a_7f3c1e2d4a02);

pub const MAX_TEXT_BYTES: usize = 200 * 1024;
pub const MAX_IMAGE_BYTES: usize = 3 * 1024 * 1024;

/// Raw bytes per `ClipChunk` (about 16 KB once base64-encoded).
const CHUNK_BYTES: usize = 12 * 1024;
/// Longest accepted line. A full chunk line is ~16.5 KB.
const MAX_LINE: usize = 64 * 1024;
const MAX_CHUNKS: u32 = 4096;
const PROTOCOL_VERSION: u32 = 1;

const HANDSHAKE_TIMEOUT: Duration = Duration::from_secs(10);
/// Longest we wait for the next chunk of a transfer already under way.
const CHUNK_IDLE_TIMEOUT: Duration = Duration::from_secs(30);
const ACK_BASE_TIMEOUT: Duration = Duration::from_secs(20);
/// Dials that may fail (or open a profile whose stream never arrives) in a
/// row before a queued clip is given up on. Between them the wait grows, see
/// [`dial_backoff`]; a manual "Send clipboard now" resets the count.
const MAX_DIAL_FAILURES: u32 = 4;
/// A queued clip older than this is dropped rather than delivered long after
/// the user copied it.
const PENDING_MAX_AGE: Duration = Duration::from_secs(150);
/// How often the hub re-checks whether a queued clip can be dialled now.
const HUB_TICK: Duration = Duration::from_secs(2);

/// Wait before the next dial after `failures` consecutive failures. Short
/// enough that a copy still arrives, long enough not to keep paging a phone
/// that is out of range (which also costs Wi-Fi throughput on a shared chip).
fn dial_backoff(failures: u32) -> Duration {
    match failures {
        0 | 1 => Duration::from_secs(5),
        2 => Duration::from_secs(12),
        3 => Duration::from_secs(25),
        _ => Duration::from_secs(40),
    }
}

// ---------------------------------------------------------------------------
// Public types

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ClipKind {
    Text,
    Image,
}

impl ClipKind {
    fn wire(self) -> &'static str {
        match self {
            ClipKind::Text => "text",
            ClipKind::Image => "image",
        }
    }

    fn from_wire(s: &str) -> Option<Self> {
        match s {
            "text" => Some(ClipKind::Text),
            "image" => Some(ClipKind::Image),
            _ => None,
        }
    }
}

/// One clipboard item, ready to send or just received.
#[derive(Debug, Clone)]
pub struct ClipPayload {
    pub kind: ClipKind,
    pub mime: String,
    pub data: Vec<u8>,
    pub sha256: String,
    /// True when produced by automatic sync (as opposed to the user pressing
    /// "Send clipboard now"). A receiver with sync switched off ignores
    /// automatic items but accepts manual ones.
    pub auto: bool,
}

impl ClipPayload {
    pub fn text(text: &str, auto: bool) -> Result<Self> {
        let data = text.as_bytes().to_vec();
        if data.is_empty() {
            bail!("clipboard text is empty");
        }
        if data.len() > MAX_TEXT_BYTES {
            bail!(
                "text is too large ({} KB, limit {} KB)",
                data.len() / 1024,
                MAX_TEXT_BYTES / 1024
            );
        }
        Ok(Self::build(ClipKind::Text, "text/plain", data, auto))
    }

    /// `mime` must be `image/png` or `image/jpeg`.
    pub fn image(data: Vec<u8>, mime: &str, auto: bool) -> Result<Self> {
        if data.is_empty() {
            bail!("clipboard image is empty");
        }
        if data.len() > MAX_IMAGE_BYTES {
            bail!(
                "image is too large ({:.1} MB, limit {} MB)",
                data.len() as f64 / (1024.0 * 1024.0),
                MAX_IMAGE_BYTES / (1024 * 1024)
            );
        }
        if mime != "image/png" && mime != "image/jpeg" {
            bail!("unsupported image type {mime}");
        }
        Ok(Self::build(ClipKind::Image, mime, data, auto))
    }

    fn build(kind: ClipKind, mime: &str, data: Vec<u8>, auto: bool) -> Self {
        let sha256 = sha256_hex(&data);
        Self {
            kind,
            mime: mime.to_string(),
            data,
            sha256,
            auto,
        }
    }

    /// Short human description, e.g. `text, 1.2 KB` / `image, 840 KB`.
    pub fn describe(&self) -> String {
        let kind = match self.kind {
            ClipKind::Text => "text",
            ClipKind::Image => "image",
        };
        format!("{kind}, {}", human_bytes(self.data.len()))
    }
}

pub fn sha256_hex(data: &[u8]) -> String {
    hex::encode(Sha256::digest(data))
}

pub fn human_bytes(n: usize) -> String {
    if n < 1024 {
        format!("{n} B")
    } else if n < 1024 * 1024 {
        format!("{:.1} KB", n as f64 / 1024.0)
    } else {
        format!("{:.1} MB", n as f64 / (1024.0 * 1024.0))
    }
}

/// UI -> backend.
pub enum ClipCmd {
    /// Send this clip to the phone. `manual` bypasses the dial back-off.
    Send { payload: ClipPayload, manual: bool },
}

/// Backend -> UI.
pub enum ClipEvent {
    /// A clip arrived and passed every check (size, hash, UTF-8 for text).
    Received(ClipPayload),
    Info(String),
    Error(String),
    /// Name of the connected phone, or `None` when no link is up.
    Link(Option<String>),
}

// ---------------------------------------------------------------------------
// Wire messages

#[derive(Debug, Clone, Serialize, Deserialize)]
enum ClipMsg {
    ClipHello {
        device_id: String,
        name: String,
        version: u32,
    },
    ClipMeta {
        id: String,
        kind: String,
        mime: String,
        size: u64,
        sha256: String,
        chunks: u32,
        #[serde(default)]
        auto: bool,
    },
    ClipChunk {
        id: String,
        seq: u32,
        data: String,
    },
    ClipAck {
        id: String,
        ok: bool,
        #[serde(default)]
        message: String,
    },
}

// ---------------------------------------------------------------------------
// base64 (standard alphabet, padded). Small enough not to need a dependency.

const B64: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";

pub fn b64_encode(data: &[u8]) -> String {
    let mut out = String::with_capacity(data.len().div_ceil(3) * 4);
    for chunk in data.chunks(3) {
        let b0 = chunk[0] as u32;
        let b1 = chunk.get(1).copied().unwrap_or(0) as u32;
        let b2 = chunk.get(2).copied().unwrap_or(0) as u32;
        let n = (b0 << 16) | (b1 << 8) | b2;
        out.push(B64[((n >> 18) & 63) as usize] as char);
        out.push(B64[((n >> 12) & 63) as usize] as char);
        out.push(if chunk.len() > 1 {
            B64[((n >> 6) & 63) as usize] as char
        } else {
            '='
        });
        out.push(if chunk.len() > 2 {
            B64[(n & 63) as usize] as char
        } else {
            '='
        });
    }
    out
}

pub fn b64_decode(s: &str) -> Option<Vec<u8>> {
    fn val(c: u8) -> Option<u32> {
        match c {
            b'A'..=b'Z' => Some((c - b'A') as u32),
            b'a'..=b'z' => Some((c - b'a') as u32 + 26),
            b'0'..=b'9' => Some((c - b'0') as u32 + 52),
            b'+' => Some(62),
            b'/' => Some(63),
            _ => None,
        }
    }
    let bytes = s.trim().as_bytes();
    if bytes.len() % 4 != 0 {
        return None;
    }
    let mut out = Vec::with_capacity(bytes.len() / 4 * 3);
    for quad in bytes.chunks(4) {
        let pad = quad.iter().rev().take_while(|&&c| c == b'=').count();
        if pad > 2 {
            return None;
        }
        let mut n: u32 = 0;
        for (i, &c) in quad.iter().enumerate() {
            let v = if c == b'=' {
                if i < 4 - pad {
                    return None;
                }
                0
            } else {
                val(c)?
            };
            n = (n << 6) | v;
        }
        out.push((n >> 16) as u8);
        if pad < 2 {
            out.push((n >> 8) as u8);
        }
        if pad < 1 {
            out.push(n as u8);
        }
    }
    Some(out)
}

// ---------------------------------------------------------------------------
// Which phone are we talking to?

/// The registered phone's Bluetooth address: Settings override, then the
/// identity registry (written whenever a Bluetooth handshake or an incoming
/// clipboard link taught us the address), and only last the keyring. The
/// keyring is a D-Bus round trip that can stall while the login keyring is
/// locked, so it must never be what a clipboard dial or an incoming link's
/// authorisation depends on -- hence also the timeout.
async fn known_phone_address() -> Option<Address> {
    if let Some(a) = crate::settings::load()
        .bt_mac
        .and_then(|m| m.trim().parse::<Address>().ok())
    {
        return Some(a);
    }
    if let Some(a) = crate::identity::only_known_device()
        .and_then(|k| k.bt_address)
        .and_then(|s| s.parse::<Address>().ok())
    {
        return Some(a);
    }
    if let Ok(Ok(Some((mac, _name)))) =
        tokio::time::timeout(Duration::from_secs(3), crate::keyring::load_device()).await
    {
        if let Ok(a) = mac.parse::<Address>() {
            return Some(a);
        }
    }
    None
}

/// An incoming link is accepted only from the registered phone: either its
/// Bluetooth address is the one we know, or its persistent device ID is.
/// (BlueZ already required the device to be paired.) A phone recognised by ID
/// has its address remembered, so dialling it later needs no keyring.
async fn is_authorized(peer_addr: Option<Address>, peer_id: Option<Uuid>) -> bool {
    if let (Some(a), Some(known)) = (peer_addr, known_phone_address().await) {
        if a == known {
            return true;
        }
    }
    if let (Some(id), Some(known)) = (peer_id, crate::identity::only_known_device()) {
        if known.device_id == id {
            if let Some(a) = peer_addr {
                let _ = crate::identity::set_bt_address(id, &a.to_string());
            }
            return true;
        }
    }
    false
}

fn local_name() -> String {
    std::env::var("HOSTNAME")
        .ok()
        .filter(|s| !s.is_empty())
        .or_else(|| {
            std::process::Command::new("hostname")
                .output()
                .ok()
                .and_then(|o| String::from_utf8(o.stdout).ok())
                .map(|s| s.trim().to_string())
                .filter(|s| !s.is_empty())
        })
        .unwrap_or_else(|| "Laptop".to_string())
}

// ---------------------------------------------------------------------------
// Backend entry point

/// Runs the clipboard backend until `cmd_rx` closes. Owns its own BlueZ
/// session and RFCOMM profile, independent of the file-transfer controller.
///
/// `sync_enabled` mirrors the UI switch: while it is off, automatic items
/// from the phone are acknowledged but not delivered to the UI.
pub async fn run(
    mut cmd_rx: mpsc::UnboundedReceiver<ClipCmd>,
    evt_tx: mpsc::UnboundedSender<ClipEvent>,
    my_id: Uuid,
    sync_enabled: Arc<AtomicBool>,
) {
    let (session, adapter, mut profile_handle) = match setup().await {
        Ok(v) => v,
        Err(e) => {
            let msg = format!("Clipboard sync unavailable: {e:#}");
            let _ = evt_tx.send(ClipEvent::Error(msg.clone()));
            while let Some(ClipCmd::Send { .. }) = cmd_rx.recv().await {
                let _ = evt_tx.send(ClipEvent::Error(msg.clone()));
            }
            return;
        }
    };
    let _session = session; // keeps the D-Bus connection (and the profile) alive

    let (hub_tx, mut hub_rx) = mpsc::unbounded_channel::<HubMsg>();
    let ctx = LinkCtx {
        hub_tx: hub_tx.clone(),
        evt_tx: evt_tx.clone(),
        my_id,
        sync_enabled,
    };

    let mut links: Vec<(u64, mpsc::UnboundedSender<Arc<ClipPayload>>)> = Vec::new();
    let mut pending: Option<(Arc<ClipPayload>, Instant)> = None;
    let mut dialing = false;
    let mut backoff_until: Option<Instant> = None;
    let mut fail_count: u32 = 0;
    let mut last_retry_sha: Option<String> = None;
    let mut next_id: u64 = 1;
    let mut tick = tokio::time::interval(HUB_TICK);

    loop {
        tokio::select! {
            cmd = cmd_rx.recv() => {
                let Some(ClipCmd::Send { payload, manual }) = cmd else { break };
                let payload = Arc::new(payload);
                if deliver(&mut links, &payload) {
                    continue;
                }
                if manual {
                    // The user asked explicitly: forget earlier failures.
                    fail_count = 0;
                    backoff_until = None;
                }
                // The newest clip replaces any older one still waiting. It is
                // kept (not dropped) while the phone is out of reach or a file
                // transfer is running; the tick below dials when it can.
                pending = Some((payload, Instant::now()));
                try_start_dial(&adapter, &hub_tx, &mut dialing, backoff_until);
            }

            msg = hub_rx.recv() => {
                let Some(msg) = msg else { break };
                match msg {
                    HubMsg::LinkUp { id, out, name } => {
                        links.push((id, out));
                        fail_count = 0;
                        backoff_until = None;
                        let _ = evt_tx.send(ClipEvent::Link(Some(name)));
                        if let Some((p, _)) = pending.take() {
                            deliver(&mut links, &p);
                        }
                    }
                    HubMsg::LinkDown { id, unsent } => {
                        links.retain(|(i, _)| *i != id);
                        if links.is_empty() {
                            let _ = evt_tx.send(ClipEvent::Link(None));
                        }
                        if let Some(p) = unsent {
                            // One automatic retry per clip when a link died under it.
                            if last_retry_sha.as_deref() == Some(p.sha256.as_str()) {
                                let _ = evt_tx.send(ClipEvent::Error(
                                    "Clipboard could not be delivered to the phone".into(),
                                ));
                            } else {
                                last_retry_sha = Some(p.sha256.clone());
                                if !deliver(&mut links, &p) {
                                    pending = Some((p, Instant::now()));
                                    try_start_dial(&adapter, &hub_tx, &mut dialing, backoff_until);
                                }
                            }
                        }
                    }
                    HubMsg::DialDone(result) => {
                        dialing = false;
                        match result {
                            // Opened via the BlueZ profile: the stream arrives
                            // through `profile_handle` below, like any inbound
                            // link. Counted as a failure until `LinkUp` proves
                            // it worked, so a stream that never arrives cannot
                            // make us dial in a tight loop.
                            Ok(None) => {
                                fail_count += 1;
                                backoff_until = Some(Instant::now() + Duration::from_secs(10));
                            }
                            Ok(Some(stream)) => {
                                fail_count += 1;
                                backoff_until = Some(Instant::now() + Duration::from_secs(10));
                                let id = next_id;
                                next_id += 1;
                                tokio::spawn(run_link(stream, id, ctx.clone()));
                            }
                            Err(e) => {
                                fail_count += 1;
                                backoff_until = Some(Instant::now() + dial_backoff(fail_count));
                                let _ = evt_tx.send(ClipEvent::Error(format!(
                                    "Clipboard: phone not reachable over Bluetooth yet ({e})"
                                )));
                            }
                        }
                    }
                }
            }

            req = profile_handle.next() => {
                match req {
                    Some(req) => match req.accept() {
                        Ok(stream) => {
                            let id = next_id;
                            next_id += 1;
                            tokio::spawn(run_link(stream, id, ctx.clone()));
                        }
                        Err(e) => {
                            let _ = evt_tx.send(ClipEvent::Error(format!(
                                "Clipboard: could not accept Bluetooth connection: {e}"
                            )));
                        }
                    },
                    None => {
                        let _ = evt_tx.send(ClipEvent::Error(
                            "Clipboard: Bluetooth profile closed".into(),
                        ));
                        break;
                    }
                }
            }

            _ = tick.tick() => {
                if let Some((_, since)) = &pending {
                    let too_old = since.elapsed() > PENDING_MAX_AGE && !dialing;
                    let gave_up = fail_count >= MAX_DIAL_FAILURES && !dialing && links.is_empty();
                    if gave_up || too_old {
                        pending = None;
                        fail_count = 0;
                        backoff_until = None;
                        let _ = evt_tx.send(ClipEvent::Error(
                            "Clipboard: the phone did not answer over Bluetooth. Is Voltless running on it?".into(),
                        ));
                    } else if links.is_empty() {
                        try_start_dial(&adapter, &hub_tx, &mut dialing, backoff_until);
                    }
                }
            }
        }
    }
}

/// Starts a dial if one may start now: none already running, the back-off has
/// passed and no file transfer is using Bluetooth/Wi-Fi. Otherwise the clip
/// simply stays queued and the hub tick tries again.
fn try_start_dial(
    adapter: &Adapter,
    hub_tx: &mpsc::UnboundedSender<HubMsg>,
    dialing: &mut bool,
    backoff_until: Option<Instant>,
) {
    if *dialing {
        return;
    }
    if backoff_until.is_some_and(|t| Instant::now() < t) {
        return;
    }
    if crate::bluetooth::TRANSFER_ACTIVE.load(Ordering::SeqCst) {
        return;
    }
    *dialing = true;
    spawn_dial(adapter, hub_tx);
}

async fn setup() -> Result<(Session, Adapter, ProfileHandle)> {
    let session = Session::new()
        .await
        .context("failed to open BlueZ session")?;
    let adapter = session
        .default_adapter()
        .await
        .context("no default Bluetooth adapter")?;
    let profile = Profile {
        uuid: CLIP_UUID,
        name: Some("voltless-clipboard".to_string()),
        require_authentication: Some(true),
        require_authorization: Some(false),
        // We connect explicitly, so there is always a clear dialler.
        auto_connect: Some(false),
        ..Default::default()
    };
    let handle = session
        .register_profile(profile)
        .await
        .context("failed to register the clipboard RFCOMM profile with BlueZ")?;
    Ok((session, adapter, handle))
}

enum HubMsg {
    /// A link finished its handshake and may carry clips.
    LinkUp {
        id: u64,
        out: mpsc::UnboundedSender<Arc<ClipPayload>>,
        name: String,
    },
    LinkDown {
        id: u64,
        /// A clip that was written (or being written) but never acknowledged.
        unsent: Option<Arc<ClipPayload>>,
    },
    /// `Ok(None)`: connect_profile succeeded, the stream comes via the profile
    /// handle. `Ok(Some)`: a direct RFCOMM stream.
    DialDone(Result<Option<RfcommStream>, String>),
}

#[derive(Clone)]
struct LinkCtx {
    hub_tx: mpsc::UnboundedSender<HubMsg>,
    evt_tx: mpsc::UnboundedSender<ClipEvent>,
    my_id: Uuid,
    sync_enabled: Arc<AtomicBool>,
}

/// Hands `payload` to the newest live link. Dead links are dropped.
fn deliver(
    links: &mut Vec<(u64, mpsc::UnboundedSender<Arc<ClipPayload>>)>,
    payload: &Arc<ClipPayload>,
) -> bool {
    while let Some((_, tx)) = links.last() {
        if tx.send(payload.clone()).is_ok() {
            return true;
        }
        links.pop();
    }
    false
}

fn spawn_dial(adapter: &Adapter, hub_tx: &mpsc::UnboundedSender<HubMsg>) {
    let adapter = adapter.clone();
    let tx = hub_tx.clone();
    tokio::spawn(async move {
        let result = dial(&adapter).await.map_err(|e| format!("{e:#}"));
        let _ = tx.send(HubMsg::DialDone(result));
    });
}

/// Opens the clipboard channel to the registered phone: first through BlueZ
/// (`connect_profile`, which needs the phone's SDP record), then, if that
/// fails, through a direct SDP lookup + raw RFCOMM connect.
///
/// There is deliberately no up-front `Device.Connect`: it tries every profile
/// the phone offers, commonly fails with "profile unavailable" for a phone that
/// only has our custom services (which used to abort the whole dial), and
/// `connect_profile` / the raw connect bring the link up by themselves. The
/// whole connect phase runs under the global Bluetooth dial lock shared with the
/// file-transfer control channel, so the two never page the phone at once.
async fn dial(adapter: &Adapter) -> Result<Option<RfcommStream>> {
    let addr = known_phone_address().await.ok_or_else(|| {
        anyhow!(
            "no phone registered yet (connect once over Wi-Fi or Bluetooth from the main window)"
        )
    })?;
    crate::bluetooth::ensure_adapter_powered(adapter).await?;
    let device = adapter
        .device(addr)
        .context("failed to look up Bluetooth device")?;
    if !device.is_paired().await.unwrap_or(false) {
        bail!("{addr} is not paired");
    }
    crate::bluetooth::with_bt_dial(dial_locked(addr, &device)).await
}

async fn dial_locked(addr: Address, device: &bluer::Device) -> Result<Option<RfcommStream>> {
    if let Ok(Ok(())) =
        tokio::time::timeout(Duration::from_secs(12), device.connect_profile(&CLIP_UUID)).await
    {
        return Ok(None);
    }

    let channels = crate::bluetooth::find_rfcomm_channels_for(addr, CLIP_UUID).await?;
    if channels.is_empty() {
        bail!("the phone is not offering the clipboard service (is Voltless running, and updated, on it?)");
    }
    let mut last: Option<anyhow::Error> = None;
    for channel in channels {
        let sa = bluer::rfcomm::SocketAddr::new(addr, channel);
        match tokio::time::timeout(Duration::from_secs(6), RfcommStream::connect(sa)).await {
            Ok(Ok(stream)) => return Ok(Some(stream)),
            Ok(Err(e)) => last = Some(anyhow!("RFCOMM channel {channel} refused: {e}")),
            Err(_) => last = Some(anyhow!("RFCOMM channel {channel} timed out")),
        }
    }
    Err(last.unwrap_or_else(|| anyhow!("could not open the clipboard channel")))
}

// ---------------------------------------------------------------------------
// One link

type SharedWriter = Arc<Mutex<WriteHalf<RfcommStream>>>;

async fn send_msg(writer: &SharedWriter, msg: &ClipMsg) -> Result<()> {
    let mut line = serde_json::to_vec(msg)?;
    line.push(b'\n');
    let mut w = writer.lock().await;
    w.write_all(&line).await?;
    w.flush().await?;
    Ok(())
}

async fn run_link(stream: RfcommStream, id: u64, ctx: LinkCtx) {
    let peer_addr = stream.peer_addr().ok().map(|a| a.addr);
    let (rd, wr) = tokio::io::split(stream);
    let writer: SharedWriter = Arc::new(Mutex::new(wr));
    let (out_tx, out_rx) = mpsc::unbounded_channel::<Arc<ClipPayload>>();
    let (auth_tx, auth_rx) = oneshot::channel::<()>();
    let (ack_tx, ack_rx) = mpsc::unbounded_channel::<(String, bool, String)>();
    let unsent: Arc<std::sync::Mutex<Option<Arc<ClipPayload>>>> =
        Arc::new(std::sync::Mutex::new(None));

    let reader_fut = reader_loop(
        rd,
        writer.clone(),
        ctx.clone(),
        id,
        peer_addr,
        out_tx,
        auth_tx,
        ack_tx,
    );
    let writer_fut = writer_loop(
        writer.clone(),
        ctx.clone(),
        out_rx,
        auth_rx,
        ack_rx,
        unsent.clone(),
    );

    // Both halves run concurrently so a big incoming clip can never deadlock
    // against a big outgoing one. Either ending tears the link down.
    let reason = tokio::select! {
        r = reader_fut => r,
        w = writer_fut => w,
    };
    if let Err(e) = reason {
        let _ = ctx
            .evt_tx
            .send(ClipEvent::Error(format!("Clipboard link closed: {e:#}")));
    }
    let leftover = unsent.lock().ok().and_then(|mut g| g.take());
    let _ = ctx.hub_tx.send(HubMsg::LinkDown {
        id,
        unsent: leftover,
    });
}

async fn writer_loop(
    writer: SharedWriter,
    ctx: LinkCtx,
    mut out_rx: mpsc::UnboundedReceiver<Arc<ClipPayload>>,
    auth_rx: oneshot::Receiver<()>,
    mut ack_rx: mpsc::UnboundedReceiver<(String, bool, String)>,
    unsent: Arc<std::sync::Mutex<Option<Arc<ClipPayload>>>>,
) -> Result<()> {
    send_msg(
        &writer,
        &ClipMsg::ClipHello {
            device_id: ctx.my_id.to_string(),
            name: local_name(),
            version: PROTOCOL_VERSION,
        },
    )
    .await?;
    // Nothing is sent until the peer has proven to be the registered phone.
    auth_rx
        .await
        .map_err(|_| anyhow!("peer was not accepted"))?;

    while let Some(mut payload) = out_rx.recv().await {
        // Only the newest clip matters; skip any that queued up meanwhile.
        while let Ok(newer) = out_rx.try_recv() {
            payload = newer;
        }
        if let Ok(mut g) = unsent.lock() {
            *g = Some(payload.clone());
        }
        let id = Uuid::new_v4().to_string();
        write_payload(&writer, &id, &payload).await?;

        let limit =
            ACK_BASE_TIMEOUT + Duration::from_secs((payload.data.len() / (30 * 1024)) as u64);
        let deadline = Instant::now() + limit;
        loop {
            let left = deadline.saturating_duration_since(Instant::now());
            match tokio::time::timeout(left, ack_rx.recv()).await {
                Err(_) => bail!("no confirmation from the phone"),
                Ok(None) => bail!("link closed"),
                Ok(Some((ack_id, ok, message))) => {
                    if ack_id != id {
                        continue;
                    }
                    if let Ok(mut g) = unsent.lock() {
                        *g = None;
                    }
                    if ok {
                        let text = if message.is_empty() {
                            format!("Sent {} to the phone", payload.describe())
                        } else {
                            format!("Phone: {message}")
                        };
                        let _ = ctx.evt_tx.send(ClipEvent::Info(text));
                    } else {
                        let _ = ctx.evt_tx.send(ClipEvent::Error(format!(
                            "Phone did not accept the clipboard: {message}"
                        )));
                    }
                    break;
                }
            }
        }
    }
    Ok(())
}

async fn write_payload(writer: &SharedWriter, id: &str, p: &ClipPayload) -> Result<()> {
    let chunks = p.data.chunks(CHUNK_BYTES).count() as u32;
    send_msg(
        writer,
        &ClipMsg::ClipMeta {
            id: id.to_string(),
            kind: p.kind.wire().to_string(),
            mime: p.mime.clone(),
            size: p.data.len() as u64,
            sha256: p.sha256.clone(),
            chunks,
            auto: p.auto,
        },
    )
    .await?;
    for (seq, chunk) in p.data.chunks(CHUNK_BYTES).enumerate() {
        send_msg(
            writer,
            &ClipMsg::ClipChunk {
                id: id.to_string(),
                seq: seq as u32,
                data: b64_encode(chunk),
            },
        )
        .await?;
    }
    Ok(())
}

/// A clip currently being reassembled from chunks.
struct Incoming {
    id: String,
    kind: ClipKind,
    mime: String,
    size: usize,
    sha256: String,
    chunks: u32,
    next_seq: u32,
    auto: bool,
    buf: Vec<u8>,
}

#[allow(clippy::too_many_arguments)]
async fn reader_loop(
    rd: ReadHalf<RfcommStream>,
    writer: SharedWriter,
    ctx: LinkCtx,
    id: u64,
    peer_addr: Option<Address>,
    out_tx: mpsc::UnboundedSender<Arc<ClipPayload>>,
    auth_tx: oneshot::Sender<()>,
    ack_tx: mpsc::UnboundedSender<(String, bool, String)>,
) -> Result<()> {
    let mut reader = BufReader::new(rd);
    // Kept outside the loop so a read cancelled by a timeout resumes the
    // same line instead of losing bytes.
    let mut line: Vec<u8> = Vec::new();
    let mut auth_tx = Some(auth_tx);
    let mut authed = false;
    let mut incoming: Option<Incoming> = None;
    let handshake_deadline = Instant::now() + HANDSHAKE_TIMEOUT;
    let mut garbage = 0u8;

    loop {
        let wait: Option<Duration> = if !authed {
            Some(handshake_deadline.saturating_duration_since(Instant::now()))
        } else if incoming.is_some() {
            Some(CHUNK_IDLE_TIMEOUT)
        } else {
            None
        };

        let n = match wait {
            Some(d) => match tokio::time::timeout(d, reader.read_until(b'\n', &mut line)).await {
                Ok(r) => r?,
                Err(_) => {
                    if !authed {
                        bail!("handshake timed out");
                    }
                    if let Some(inc) = incoming.take() {
                        let _ = send_msg(
                            &writer,
                            &ClipMsg::ClipAck {
                                id: inc.id,
                                ok: false,
                                message: "transfer timed out".into(),
                            },
                        )
                        .await;
                    }
                    continue;
                }
            },
            None => reader.read_until(b'\n', &mut line).await?,
        };

        if line.len() > MAX_LINE {
            bail!("line too long; not a Voltless clipboard peer");
        }
        if n == 0 || line.last() != Some(&b'\n') {
            return Ok(()); // closed
        }
        let raw = std::mem::take(&mut line);
        let text = String::from_utf8_lossy(&raw);
        let trimmed = text.trim();
        if trimmed.is_empty() {
            continue;
        }
        let msg: ClipMsg = match serde_json::from_str(trimmed) {
            Ok(m) => {
                garbage = 0;
                m
            }
            Err(_) => {
                if !trimmed.starts_with('{') {
                    garbage += 1;
                    if garbage >= 2 {
                        bail!("peer is not speaking the clipboard protocol");
                    }
                }
                continue;
            }
        };

        match msg {
            ClipMsg::ClipHello {
                device_id, name, ..
            } => {
                if authed {
                    continue;
                }
                let peer_id = Uuid::parse_str(&device_id).ok();
                if !is_authorized(peer_addr, peer_id).await {
                    bail!("rejected a clipboard connection from an unregistered device");
                }
                authed = true;
                if let Some(tx) = auth_tx.take() {
                    let _ = tx.send(());
                }
                let _ = ctx.hub_tx.send(HubMsg::LinkUp {
                    id,
                    out: out_tx.clone(),
                    name,
                });
            }

            ClipMsg::ClipMeta {
                id: clip_id,
                kind,
                mime,
                size,
                sha256,
                chunks,
                auto,
            } if authed => {
                incoming = None;
                let verdict = validate_meta(&kind, &mime, size, chunks, &sha256);
                match verdict {
                    Err(why) => {
                        send_msg(
                            &writer,
                            &ClipMsg::ClipAck {
                                id: clip_id,
                                ok: false,
                                message: why,
                            },
                        )
                        .await?;
                    }
                    Ok(kind) => {
                        if auto && !ctx.sync_enabled.load(Ordering::Relaxed) {
                            // Answer up front, as a success carrying an explanation,
                            // so the sender doesn't show an error for every copy.
                            // It still streams the chunks; they are dropped
                            // because `incoming` stays `None`.
                            send_msg(
                                &writer,
                                &ClipMsg::ClipAck {
                                    id: clip_id,
                                    ok: true,
                                    message: "ignored, clipboard sync is off on the laptop".into(),
                                },
                            )
                            .await?;
                        } else {
                            incoming = Some(Incoming {
                                id: clip_id,
                                kind,
                                mime,
                                size: size as usize,
                                sha256: sha256.to_ascii_lowercase(),
                                chunks,
                                next_seq: 0,
                                auto,
                                buf: Vec::with_capacity(size as usize),
                            });
                        }
                    }
                }
            }

            ClipMsg::ClipChunk {
                id: clip_id,
                seq,
                data,
            } if authed => {
                let Some(inc) = incoming.as_mut() else {
                    continue; // stray chunk (e.g. of a clip we declined)
                };
                if inc.id != clip_id {
                    continue;
                }
                let failure = match b64_decode(&data) {
                    None => Some("corrupt chunk"),
                    Some(_) if seq != inc.next_seq => Some("chunk out of order"),
                    Some(bytes) if inc.buf.len() + bytes.len() > inc.size => {
                        Some("more data than announced")
                    }
                    Some(bytes) => {
                        inc.buf.extend_from_slice(&bytes);
                        inc.next_seq += 1;
                        None
                    }
                };
                if let Some(why) = failure {
                    let cid = inc.id.clone();
                    incoming = None;
                    send_msg(
                        &writer,
                        &ClipMsg::ClipAck {
                            id: cid,
                            ok: false,
                            message: why.into(),
                        },
                    )
                    .await?;
                    continue;
                }
                if inc.next_seq == inc.chunks {
                    let done = incoming.take().expect("incoming was Some");
                    let ack = finish_incoming(done, &ctx);
                    send_msg(&writer, &ack).await?;
                }
            }

            ClipMsg::ClipAck {
                id: ack_id,
                ok,
                message,
            } if authed => {
                let _ = ack_tx.send((ack_id, ok, message));
            }

            // Anything before the handshake, or a newer message type: ignore.
            _ => {}
        }
    }
}

fn validate_meta(
    kind: &str,
    mime: &str,
    size: u64,
    chunks: u32,
    sha256: &str,
) -> std::result::Result<ClipKind, String> {
    let kind = ClipKind::from_wire(kind).ok_or_else(|| "unsupported clipboard type".to_string())?;
    let cap = match kind {
        ClipKind::Text => MAX_TEXT_BYTES,
        ClipKind::Image => MAX_IMAGE_BYTES,
    };
    if size == 0 {
        return Err("empty clipboard".into());
    }
    if size as usize > cap {
        return Err(match kind {
            ClipKind::Text => format!("text is larger than {} KB", MAX_TEXT_BYTES / 1024),
            ClipKind::Image => format!(
                "image is larger than {} MB",
                MAX_IMAGE_BYTES / (1024 * 1024)
            ),
        });
    }
    let mime_ok = match kind {
        ClipKind::Text => mime == "text/plain",
        ClipKind::Image => mime == "image/png" || mime == "image/jpeg",
    };
    if !mime_ok {
        return Err(format!("unsupported content type {mime}"));
    }
    if chunks == 0 || chunks > MAX_CHUNKS || (chunks as u64) > size {
        return Err("invalid chunk count".into());
    }
    if sha256.len() != 64 || !sha256.bytes().all(|b| b.is_ascii_hexdigit()) {
        return Err("invalid checksum".into());
    }
    Ok(kind)
}

/// Verifies a fully reassembled clip, hands it to the UI and builds the ack.
fn finish_incoming(inc: Incoming, ctx: &LinkCtx) -> ClipMsg {
    let fail = |why: &str| ClipMsg::ClipAck {
        id: inc.id.clone(),
        ok: false,
        message: why.to_string(),
    };
    if inc.buf.len() != inc.size {
        return fail("size mismatch");
    }
    if sha256_hex(&inc.buf) != inc.sha256 {
        return fail("checksum mismatch");
    }
    if inc.kind == ClipKind::Text && std::str::from_utf8(&inc.buf).is_err() {
        return fail("text is not valid UTF-8");
    }
    let payload = ClipPayload {
        kind: inc.kind,
        mime: inc.mime.clone(),
        sha256: inc.sha256.clone(),
        auto: inc.auto,
        data: inc.buf,
    };
    let _ = ctx.evt_tx.send(ClipEvent::Received(payload));
    ClipMsg::ClipAck {
        id: inc.id,
        ok: true,
        message: String::new(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn base64_round_trip() {
        for len in 0..40usize {
            let data: Vec<u8> = (0..len).map(|i| (i * 37 + 11) as u8).collect();
            let enc = b64_encode(&data);
            assert_eq!(b64_decode(&enc).unwrap(), data, "len {len}");
        }
        assert_eq!(b64_encode(b"Man"), "TWFu");
        assert_eq!(b64_encode(b"Ma"), "TWE=");
        assert_eq!(b64_encode(b"M"), "TQ==");
        assert!(b64_decode("TW=u").is_none());
        assert!(b64_decode("T").is_none());
    }

    #[test]
    fn meta_validation() {
        let sha = "0".repeat(64);
        assert!(validate_meta("text", "text/plain", 10, 1, &sha).is_ok());
        assert!(
            validate_meta("text", "text/plain", (MAX_TEXT_BYTES + 1) as u64, 20, &sha).is_err()
        );
        assert!(validate_meta("image", "image/gif", 10, 1, &sha).is_err());
        assert!(validate_meta("video", "video/mp4", 10, 1, &sha).is_err());
        assert!(validate_meta("text", "text/plain", 10, 0, &sha).is_err());
    }

    #[test]
    fn hello_json_shape_matches_android() {
        let m = ClipMsg::ClipAck {
            id: "x".into(),
            ok: true,
            message: String::new(),
        };
        let j = serde_json::to_string(&m).unwrap();
        assert_eq!(j, r#"{"ClipAck":{"id":"x","ok":true,"message":""}}"#);
    }
}
