//! The background mode (`airdrop-lan --background`): the same Bluetooth, Wi-Fi
//! and clipboard backend as the window, but with **no GTK at all**. GTK, its
//! renderer, fonts, icon theme and the widget tree are what make the windowed
//! app ~150 MB; this process is only the backend plus a few child processes.
//!
//! Local clipboard access therefore goes through the small command-line tools
//! instead of GDK: `wl-clipboard` (`wl-paste`, `wl-copy`) on Wayland or `xclip`
//! on X11. Without them the daemon still transfers files; it just cannot watch
//! or fill the clipboard, and says so on stderr.
//!
//! Opening the app again (menu entry, second launch) stops this process and
//! starts the window; closing the window starts this process again.

use crate::clipboard::{
    self, ClipCmd, ClipEvent, ClipKind, ClipPayload, MAX_IMAGE_BYTES, MAX_TEXT_BYTES,
};
use crate::controller::{self, AppCommand, UiEvent};
use crate::instance::{self, Claim, Role};
use std::process::Stdio;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::time::{Duration, Instant};
use tokio::io::{AsyncBufReadExt, AsyncReadExt, AsyncWriteExt, BufReader};
use tokio::process::Command;
use tokio::sync::mpsc;

/// How often the clipboard is looked at when the compositor cannot tell us
/// about changes (GNOME Wayland, plain X11).
const POLL_EVERY: Duration = Duration::from_millis(2500);
/// Several change notifications often arrive back to back; act on the last.
const DEBOUNCE: Duration = Duration::from_millis(350);
/// Changes this soon after we set the clipboard ourselves are our own echo.
const ECHO_WINDOW: Duration = Duration::from_millis(2000);
const TOOL_TIMEOUT: Duration = Duration::from_secs(5);

/// Runs the daemon until it is killed or the GUI asks it to leave.
pub fn run() -> i32 {
    if let Claim::Running(_) = instance::claim(Role::Daemon) {
        // A window or another daemon already has the phone.
        return 0;
    }
    instance::serve(Role::Daemon);

    // Two workers and a short keep-alive: the backend is idle I/O, and every
    // extra thread is memory.
    let rt = match tokio::runtime::Builder::new_multi_thread()
        .worker_threads(2)
        .max_blocking_threads(4)
        .thread_keep_alive(Duration::from_secs(2))
        .enable_all()
        .build()
    {
        Ok(rt) => rt,
        Err(e) => {
            eprintln!("airdrop-lan: failed to start runtime: {e}");
            return 1;
        }
    };
    rt.block_on(run_async());
    instance::cleanup();
    0
}

async fn run_async() {
    let (cmd_tx, cmd_rx) = mpsc::unbounded_channel::<AppCommand>();
    let (ui_tx, ui_rx) = mpsc::unbounded_channel::<UiEvent>();
    // The controller treats a closed command channel as "UI gone": keep it open.
    let _keep_open = cmd_tx;

    let enabled = Arc::new(AtomicBool::new(crate::settings::load().clipboard_sync));
    let (clip_cmd_tx, clip_cmd_rx) = mpsc::unbounded_channel::<ClipCmd>();
    let (clip_evt_tx, clip_evt_rx) = mpsc::unbounded_channel::<ClipEvent>();
    let my_id = crate::identity::load_or_create_self()
        .map(|i| i.device_id)
        .unwrap_or_else(|_| uuid::Uuid::new_v4());

    tokio::join!(
        controller::run_controller(cmd_rx, ui_tx),
        drain_ui(ui_rx),
        clipboard::run(clip_cmd_rx, clip_evt_tx, my_id, enabled.clone()),
        bridge(clip_cmd_tx, clip_evt_rx, enabled),
    );
}

/// There is no window to update; log the interesting bits and tell the user
/// when a file has arrived.
async fn drain_ui(mut rx: mpsc::UnboundedReceiver<UiEvent>) {
    while let Some(event) = rx.recv().await {
        match event {
            UiEvent::DeviceStatus(s) | UiEvent::Status(s) => eprintln!("airdrop-lan: {s}"),
            UiEvent::Progress(_) => {}
            UiEvent::TransferFinished { ok, message } => {
                eprintln!("airdrop-lan: {message}");
                if ok {
                    notify("Voltless", &message).await;
                }
            }
        }
    }
}

/// Desktop notification via `notify-send`, when it exists. Never an error.
async fn notify(title: &str, body: &str) {
    if !on_path("notify-send") {
        return;
    }
    let _ = tokio::time::timeout(
        Duration::from_secs(3),
        Command::new("notify-send")
            .args(["-a", "Voltless", title, body])
            .stdin(Stdio::null())
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .kill_on_drop(true)
            .status(),
    )
    .await;
}

// ---------------------------------------------------------------------------
// Clipboard without GTK

#[derive(Clone, Copy, PartialEq, Eq)]
enum Tool {
    /// `wl-paste` / `wl-copy`
    Wl,
    /// `xclip`
    X,
}

fn on_path(bin: &str) -> bool {
    std::env::var_os("PATH")
        .map(|p| std::env::split_paths(&p).any(|d| d.join(bin).is_file()))
        .unwrap_or(false)
}

/// Which tool reads and writes the clipboard, and whether it can push change
/// notifications (`true`) or has to be polled (`false`).
async fn pick_backend() -> Option<(Tool, bool)> {
    let wayland =
        std::env::var_os("WAYLAND_DISPLAY").is_some() && on_path("wl-paste") && on_path("wl-copy");
    let x11 = std::env::var_os("DISPLAY").is_some() && on_path("xclip");

    if wayland {
        // `wl-paste --watch` needs the wlroots/KDE data-control protocol. On
        // GNOME it exits straight away: then poll instead.
        let probe = Command::new("wl-paste")
            .args(["--watch", "true"])
            .stdin(Stdio::null())
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .kill_on_drop(true)
            .spawn();
        if let Ok(mut child) = probe {
            let alive = tokio::time::timeout(Duration::from_millis(1500), child.wait())
                .await
                .is_err();
            let _ = child.kill().await;
            if alive {
                return Some((Tool::Wl, true));
            }
        }
        // Through XWayland xclip does not flash a window the way wl-paste can.
        if x11 {
            return Some((Tool::X, false));
        }
        return Some((Tool::Wl, false));
    }
    if x11 {
        return Some((Tool::X, false));
    }
    None
}

/// Runs a tool and returns at most `limit + 1` bytes of its stdout.
/// `None` when it failed or timed out; more than `limit` bytes means "too big".
async fn capture(cmd: &str, args: &[&str], limit: usize) -> Option<Vec<u8>> {
    let mut child = Command::new(cmd)
        .args(args)
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::null())
        .kill_on_drop(true)
        .spawn()
        .ok()?;
    let mut stdout = child.stdout.take()?;
    let mut buf: Vec<u8> = Vec::new();
    let read = tokio::time::timeout(TOOL_TIMEOUT, async {
        (&mut stdout)
            .take(limit as u64 + 1)
            .read_to_end(&mut buf)
            .await
    })
    .await;
    if !matches!(read, Ok(Ok(_))) {
        let _ = child.kill().await;
        return None;
    }
    drop(stdout);
    if buf.len() > limit {
        let _ = child.kill().await;
        return Some(buf);
    }
    match tokio::time::timeout(Duration::from_secs(2), child.wait()).await {
        Ok(Ok(status)) if status.success() => Some(buf),
        _ => None,
    }
}

async fn targets(tool: Tool) -> Vec<String> {
    let out = match tool {
        Tool::Wl => capture("wl-paste", &["--list-types"], 8192).await,
        Tool::X => {
            capture(
                "xclip",
                &["-selection", "clipboard", "-o", "-t", "TARGETS"],
                8192,
            )
            .await
        }
    };
    out.map(|bytes| {
        String::from_utf8_lossy(&bytes)
            .lines()
            .map(|l| l.trim().to_string())
            .filter(|l| !l.is_empty())
            .collect()
    })
    .unwrap_or_default()
}

async fn fetch(tool: Tool, mime: &str, limit: usize) -> Option<Vec<u8>> {
    match tool {
        Tool::Wl => capture("wl-paste", &["--no-newline", "--type", mime], limit).await,
        Tool::X => {
            capture(
                "xclip",
                &["-selection", "clipboard", "-o", "-t", mime],
                limit,
            )
            .await
        }
    }
}

/// Puts `data` on the clipboard. The tool forks into the background to keep
/// serving the selection, so it must not be killed when we drop the handle.
async fn store(tool: Tool, mime: &str, data: &[u8]) -> bool {
    let mut cmd = match tool {
        Tool::Wl => {
            let mut c = Command::new("wl-copy");
            c.args(["--type", mime]);
            c
        }
        Tool::X => {
            let mut c = Command::new("xclip");
            c.args(["-selection", "clipboard", "-t", mime, "-i"]);
            c
        }
    };
    let spawned = cmd
        .stdin(Stdio::piped())
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .kill_on_drop(false)
        .spawn();
    let Ok(mut child) = spawned else { return false };
    if let Some(mut stdin) = child.stdin.take() {
        if stdin.write_all(data).await.is_err() {
            return false;
        }
        let _ = stdin.shutdown().await;
    }
    matches!(
        tokio::time::timeout(Duration::from_secs(3), child.wait()).await,
        Ok(Ok(status)) if status.success()
    )
}

fn skip_or_err(auto: bool, message: String) -> Result<Option<ClipPayload>, String> {
    if auto {
        Ok(None)
    } else {
        Err(message)
    }
}

/// `Ok(None)`: nothing to send (empty, or deliberately skipped).
/// `Err`: something worth telling the user, e.g. too large.
async fn read_local(tool: Tool, auto: bool) -> Result<Option<ClipPayload>, String> {
    let types = targets(tool).await;
    if types.is_empty() {
        return Ok(None);
    }
    let has = |m: &str| types.iter().any(|t| t == m);
    if auto && has("x-kde-passwordManagerHint") {
        return Ok(None);
    }

    // 1. Copied files come first: file managers also offer the path as text.
    if has("text/uri-list") {
        if let Some(list) = fetch(tool, "text/uri-list", 64 * 1024).await {
            let text = String::from_utf8_lossy(&list).to_string();
            let uris: Vec<&str> = text
                .lines()
                .map(str::trim)
                .filter(|l| !l.is_empty() && !l.starts_with('#'))
                .collect();
            if !uris.is_empty() && uris.iter().all(|u| u.starts_with("file://")) {
                return file_payload(&uris, auto);
            }
        }
    }

    // 2. Text.
    for ty in [
        "text/plain;charset=utf-8",
        "UTF8_STRING",
        "text/plain",
        "STRING",
    ] {
        if !has(ty) {
            continue;
        }
        let Some(bytes) = fetch(tool, ty, MAX_TEXT_BYTES).await else {
            continue;
        };
        if bytes.len() > MAX_TEXT_BYTES {
            return Err(format!(
                "Not synced: text is too large (limit {} KB)",
                MAX_TEXT_BYTES / 1024
            ));
        }
        let text = String::from_utf8_lossy(&bytes).to_string();
        if text.is_empty() {
            continue;
        }
        return ClipPayload::text(&text, auto)
            .map(Some)
            .map_err(|e| format!("Not synced: {e}"));
    }

    // 3. Image (PNG or JPEG as the source application provides it).
    for ty in ["image/png", "image/jpeg"] {
        if !has(ty) {
            continue;
        }
        let Some(bytes) = fetch(tool, ty, MAX_IMAGE_BYTES).await else {
            continue;
        };
        if bytes.len() > MAX_IMAGE_BYTES {
            return Err(format!(
                "Not synced: image is too large for background sync (limit {} MB). \
                 Open the Voltless window to sync larger images.",
                MAX_IMAGE_BYTES / (1024 * 1024)
            ));
        }
        return ClipPayload::image(bytes, ty, auto)
            .map(Some)
            .map_err(|e| format!("Not synced: {e}"));
    }

    skip_or_err(
        auto,
        "Nothing to sync: only text and images are supported.".to_string(),
    )
}

/// A single small UTF-8 text file is sent as text; anything else is refused.
fn file_payload(uris: &[&str], auto: bool) -> Result<Option<ClipPayload>, String> {
    let unsupported = || {
        format!(
            "Files aren't synced, only text and images (text files up to {} KB work).",
            MAX_TEXT_BYTES / 1024
        )
    };
    if uris.len() != 1 {
        return skip_or_err(auto, unsupported());
    }
    let path = std::path::PathBuf::from(percent_decode(
        uris[0]
            .trim_start_matches("file://")
            .trim_start_matches("localhost"),
    ));
    let meta = std::fs::metadata(&path).map_err(|e| format!("Could not read the file: {e}"))?;
    if !meta.is_file() {
        return skip_or_err(auto, unsupported());
    }
    if meta.len() as usize > MAX_TEXT_BYTES {
        return Err(format!(
            "That file is too large to sync (limit {} KB for text files).",
            MAX_TEXT_BYTES / 1024
        ));
    }
    let bytes = std::fs::read(&path).map_err(|e| format!("Could not read the file: {e}"))?;
    if bytes.contains(&0) {
        return skip_or_err(auto, unsupported());
    }
    let Ok(text) = String::from_utf8(bytes) else {
        return skip_or_err(auto, unsupported());
    };
    ClipPayload::text(&text, auto)
        .map(Some)
        .map_err(|e| format!("Not synced: {e}"))
}

fn percent_decode(s: &str) -> String {
    let bytes = s.as_bytes();
    let mut out: Vec<u8> = Vec::with_capacity(bytes.len());
    let mut i = 0;
    while i < bytes.len() {
        if bytes[i] == b'%' && i + 2 < bytes.len() {
            let value = std::str::from_utf8(&bytes[i + 1..i + 3])
                .ok()
                .and_then(|h| u8::from_str_radix(h, 16).ok());
            if let Some(v) = value {
                out.push(v);
                i += 3;
                continue;
            }
        }
        out.push(bytes[i]);
        i += 1;
    }
    String::from_utf8_lossy(&out).to_string()
}

/// Sends a unit on `tx` for every clipboard change `wl-paste --watch` reports.
/// Restarts the watcher if it ever dies.
async fn watch_wayland(tx: mpsc::UnboundedSender<()>) {
    loop {
        let spawned = Command::new("wl-paste")
            .args(["--watch", "echo"])
            .stdin(Stdio::null())
            .stdout(Stdio::piped())
            .stderr(Stdio::null())
            .kill_on_drop(true)
            .spawn();
        if let Ok(mut child) = spawned {
            if let Some(stdout) = child.stdout.take() {
                let mut lines = BufReader::new(stdout).lines();
                // The first line is the clipboard as it already was.
                let mut first = true;
                while let Ok(Some(_)) = lines.next_line().await {
                    if first {
                        first = false;
                        continue;
                    }
                    if tx.send(()).is_err() {
                        return;
                    }
                }
            }
            let _ = child.kill().await;
        }
        tokio::time::sleep(Duration::from_secs(5)).await;
    }
}

struct Bridge {
    tool: Tool,
    cmd_tx: mpsc::UnboundedSender<ClipCmd>,
    enabled: Arc<AtomicBool>,
    last_hash: Option<String>,
    ignore_until: Option<Instant>,
    last_error: String,
}

impl Bridge {
    async fn local_changed(&mut self) {
        if !self.enabled.load(Ordering::Relaxed) {
            return;
        }
        if let Some(until) = self.ignore_until {
            if Instant::now() < until {
                return;
            }
        }
        match read_local(self.tool, true).await {
            Ok(Some(payload)) => {
                self.last_error.clear();
                if self.last_hash.as_deref() == Some(payload.sha256.as_str()) {
                    return;
                }
                self.last_hash = Some(payload.sha256.clone());
                let _ = self.cmd_tx.send(ClipCmd::Send {
                    payload,
                    manual: false,
                });
            }
            Ok(None) => self.last_error.clear(),
            Err(message) => {
                // Polling would repeat the same complaint every few seconds.
                if message != self.last_error {
                    eprintln!("airdrop-lan: {message}");
                    self.last_error = message;
                }
            }
        }
    }

    async fn apply_remote(&mut self, payload: ClipPayload) {
        if payload.auto && !self.enabled.load(Ordering::Relaxed) {
            return;
        }
        let mime: String = match payload.kind {
            ClipKind::Text => match self.tool {
                Tool::Wl => "text/plain;charset=utf-8".to_string(),
                Tool::X => "UTF8_STRING".to_string(),
            },
            ClipKind::Image => payload.mime.clone(),
        };
        // Set before writing: the change notification can arrive immediately.
        self.last_hash = Some(payload.sha256.clone());
        self.ignore_until = Some(Instant::now() + ECHO_WINDOW);
        if store(self.tool, &mime, &payload.data).await {
            eprintln!(
                "airdrop-lan: received {} from the phone",
                payload.describe()
            );
        } else {
            eprintln!("airdrop-lan: could not write the received clip to the clipboard");
        }
        // Our own write must not count as "changed" afterwards either.
        self.ignore_until = Some(Instant::now() + ECHO_WINDOW);
    }
}

/// Glue between the Bluetooth clipboard backend and the local clipboard.
async fn bridge(
    cmd_tx: mpsc::UnboundedSender<ClipCmd>,
    mut evt_rx: mpsc::UnboundedReceiver<ClipEvent>,
    enabled: Arc<AtomicBool>,
) {
    let Some((tool, push)) = pick_backend().await else {
        eprintln!(
            "airdrop-lan: no clipboard tool found (install wl-clipboard or xclip); \
             clipboard sync is off in background mode, file transfer still works"
        );
        // Keep draining so the backend never blocks on a full queue.
        while evt_rx.recv().await.is_some() {}
        return;
    };

    let mut st = Bridge {
        tool,
        cmd_tx,
        enabled,
        last_hash: None,
        ignore_until: None,
        last_error: String::new(),
    };
    // Remember what is on the clipboard right now so that starting (or
    // handing over from the window) does not re-send it.
    if let Ok(Some(current)) = read_local(tool, true).await {
        st.last_hash = Some(current.sha256);
    }

    let (watch_tx, mut watch_rx) = mpsc::unbounded_channel::<()>();
    if push {
        tokio::spawn(watch_wayland(watch_tx));
    }
    let mut poll = tokio::time::interval(POLL_EVERY);
    poll.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
    poll.tick().await; // the first tick is immediate

    loop {
        tokio::select! {
            evt = evt_rx.recv() => match evt {
                None => break,
                Some(ClipEvent::Received(payload)) => st.apply_remote(payload).await,
                Some(ClipEvent::Info(text)) => eprintln!("airdrop-lan: {text}"),
                Some(ClipEvent::Error(text)) => eprintln!("airdrop-lan: {text}"),
                Some(ClipEvent::Link(_)) => {}
            },
            Some(()) = watch_rx.recv(), if push => {
                tokio::time::sleep(DEBOUNCE).await;
                while watch_rx.try_recv().is_ok() {}
                st.local_changed().await;
            }
            _ = poll.tick(), if !push => {
                st.local_changed().await;
            }
        }
    }
}
