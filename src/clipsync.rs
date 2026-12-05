//! GTK side of clipboard sync: the "Clipboard" card on the main window, the
//! watcher for local clipboard changes, and applying clips that arrive from
//! the phone. The Bluetooth transport lives in `clipboard.rs`.
//!
//! What gets synced:
//!   * text, up to 200 KB (a single small text file copied in the file
//!     manager counts as text, other files are not synced)
//!   * images, up to 3 MB (PNG as-is, otherwise re-encoded as JPEG)
//!   * never video or other files
//!
//! Password-manager entries (which mark themselves with
//! `x-kde-passwordManagerHint`) are not sent automatically.

use crate::clipboard::{
    self, ClipCmd, ClipEvent, ClipKind, ClipPayload, MAX_IMAGE_BYTES, MAX_TEXT_BYTES,
};
use gtk::prelude::*;
use gtk::{gdk, gio, glib, Box as GtkBox, Label, Orientation};
use std::cell::{Cell, RefCell};
use std::rc::Rc;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::time::{Duration, Instant};
use tokio::sync::mpsc;

const LINK_IDLE_TEXT: &str = "Not connected · links over Bluetooth when needed";

struct State {
    clipboard: gdk::Clipboard,
    cmd_tx: mpsc::UnboundedSender<ClipCmd>,
    enabled: Arc<AtomicBool>,
    status: Label,
    link: Label,
    /// Hash of the clip most recently sent or applied, to stop echo loops.
    last_hash: RefCell<Option<String>>,
    /// Clipboard changes before this instant were caused by us.
    ignore_until: Cell<Option<Instant>>,
    timer_pending: Cell<bool>,
}

impl State {
    fn set_status(&self, text: &str, error: bool) {
        self.status.remove_css_class("voltless-status-ok");
        self.status.remove_css_class("voltless-status-error");
        if error {
            self.status.add_css_class("voltless-status-error");
        }
        self.status.set_text(text);
    }
}

/// Builds the Clipboard card, appends it to `root`, starts the Bluetooth
/// backend on its own thread and hooks up clipboard watching.
pub fn install(root: &GtkBox) {
    let Some(display) = gdk::Display::default() else {
        return;
    };
    let clipboard = display.clipboard();
    let enabled = Arc::new(AtomicBool::new(crate::settings::load().clipboard_sync));

    // --- Card
    let card = GtkBox::new(Orientation::Vertical, 10);
    card.add_css_class("voltless-card");

    let head = GtkBox::new(Orientation::Horizontal, 8);
    let title = Label::new(Some("CLIPBOARD"));
    title.set_xalign(0.0);
    title.set_hexpand(true);
    title.add_css_class("voltless-micro");
    let switch_label = Label::new(Some("Auto-sync"));
    switch_label.add_css_class("voltless-secondary");
    let switch = gtk::Switch::new();
    switch.set_active(enabled.load(Ordering::Relaxed));
    switch.set_valign(gtk::Align::Center);
    switch.set_tooltip_text(Some(
        "Send everything you copy to the phone, and apply what the phone copies. Works over Bluetooth only.",
    ));
    head.append(&title);
    head.append(&switch_label);
    head.append(&switch);

    let link = Label::new(Some(LINK_IDLE_TEXT));
    link.set_xalign(0.0);
    link.set_wrap(true);
    link.add_css_class("voltless-caption");

    let status = Label::new(Some(
        "Text up to 200 KB and images up to 3 MB. Video and files are not synced.",
    ));
    status.set_xalign(0.0);
    status.set_wrap(true);
    status.add_css_class("voltless-status");

    let (send_btn, _send_text) =
        crate::fluent_button(Some("edit-paste-symbolic"), "Send clipboard now", "");

    card.append(&head);
    card.append(&link);
    card.append(&status);
    card.append(&send_btn);
    root.append(&card);

    // --- Backend (own thread + runtime, like the file-transfer controller)
    let (cmd_tx, cmd_rx) = mpsc::unbounded_channel::<ClipCmd>();
    let (evt_tx, mut evt_rx) = mpsc::unbounded_channel::<ClipEvent>();
    let my_id = crate::identity::load_or_create_self()
        .map(|i| i.device_id)
        .unwrap_or_else(|_| uuid::Uuid::new_v4());
    {
        let enabled = enabled.clone();
        std::thread::spawn(move || {
            let rt = tokio::runtime::Builder::new_multi_thread()
                .worker_threads(1)
                .max_blocking_threads(2)
                .thread_keep_alive(std::time::Duration::from_secs(2))
                .enable_all()
                .build()
                .expect("failed to start clipboard runtime");
            rt.block_on(clipboard::run(cmd_rx, evt_tx, my_id, enabled));
        });
    }

    let state = Rc::new(State {
        clipboard: clipboard.clone(),
        cmd_tx,
        enabled: enabled.clone(),
        status,
        link,
        last_hash: RefCell::new(None),
        ignore_until: Cell::new(None),
        timer_pending: Cell::new(false),
    });

    // --- Auto-sync switch
    {
        let state = state.clone();
        switch.connect_active_notify(move |sw| {
            let on = sw.is_active();
            state.enabled.store(on, Ordering::Relaxed);
            let mut cfg = crate::settings::load();
            cfg.clipboard_sync = on;
            let _ = crate::settings::save(&cfg);
            state.set_status(
                if on {
                    "Auto-sync is on."
                } else {
                    "Auto-sync is off. Use “Send clipboard now” to send manually."
                },
                false,
            );
        });
    }

    // --- Local clipboard changes
    {
        let state = state.clone();
        clipboard.connect_changed(move |_| on_clipboard_changed(&state));
    }

    // --- Manual send
    {
        let state = state.clone();
        send_btn.connect_clicked(move |_| {
            let state = state.clone();
            glib::spawn_future_local(async move {
                send_local(state, false).await;
            });
        });
    }

    // --- Events from the backend
    {
        let state = state.clone();
        glib::spawn_future_local(async move {
            while let Some(event) = evt_rx.recv().await {
                match event {
                    ClipEvent::Received(payload) => apply_remote(&state, payload),
                    ClipEvent::Info(text) => state.set_status(&text, false),
                    ClipEvent::Error(text) => state.set_status(&text, true),
                    ClipEvent::Link(Some(name)) => state
                        .link
                        .set_text(&format!("Connected to {name} over Bluetooth")),
                    ClipEvent::Link(None) => state.link.set_text(LINK_IDLE_TEXT),
                }
            }
        });
    }
}

fn on_clipboard_changed(st: &Rc<State>) {
    if !st.enabled.load(Ordering::Relaxed) {
        return;
    }
    // Changes we made ourselves (applying a clip from the phone).
    if st.clipboard.is_local() {
        return;
    }
    if let Some(until) = st.ignore_until.get() {
        if Instant::now() < until {
            return;
        }
    }
    // Several `changed` signals often arrive back to back; handle the last.
    if st.timer_pending.replace(true) {
        return;
    }
    let st = st.clone();
    glib::timeout_add_local_once(Duration::from_millis(350), move || {
        st.timer_pending.set(false);
        let st = st.clone();
        glib::spawn_future_local(async move {
            send_local(st, true).await;
        });
    });
}

/// Reads the local clipboard and, if it holds something syncable, queues it
/// for the phone. `auto` is true for change-triggered syncs.
async fn send_local(st: Rc<State>, auto: bool) {
    match read_local(&st.clipboard, auto).await {
        Ok(Some(payload)) => {
            if auto && st.last_hash.borrow().as_deref() == Some(payload.sha256.as_str()) {
                return;
            }
            *st.last_hash.borrow_mut() = Some(payload.sha256.clone());
            st.set_status(&format!("Sending {}…", payload.describe()), false);
            let _ = st.cmd_tx.send(ClipCmd::Send {
                payload,
                manual: !auto,
            });
        }
        Ok(None) => {
            if !auto {
                st.set_status("The clipboard is empty.", true);
            }
        }
        Err(message) => st.set_status(&message, true),
    }
}

/// Applies a clip received from the phone to the local clipboard.
fn apply_remote(st: &Rc<State>, payload: ClipPayload) {
    if payload.auto && !st.enabled.load(Ordering::Relaxed) {
        return;
    }
    let result: Result<(), String> = match payload.kind {
        ClipKind::Text => match String::from_utf8(payload.data.clone()) {
            Ok(text) => {
                st.clipboard.set_text(&text);
                Ok(())
            }
            Err(_) => Err("Received text was not valid UTF-8.".to_string()),
        },
        ClipKind::Image => {
            match gdk::Texture::from_bytes(&glib::Bytes::from_owned(payload.data.clone())) {
                Ok(texture) => {
                    st.clipboard.set_texture(&texture);
                    Ok(())
                }
                Err(e) => Err(format!("Received image could not be decoded: {e}")),
            }
        }
    };
    match result {
        Ok(()) => {
            *st.last_hash.borrow_mut() = Some(payload.sha256.clone());
            st.ignore_until
                .set(Some(Instant::now() + Duration::from_millis(2000)));
            st.set_status(
                &format!("Received {} from the phone", payload.describe()),
                false,
            );
        }
        Err(message) => st.set_status(&message, true),
    }
}

fn skip_or_err(auto: bool, message: String) -> Result<Option<ClipPayload>, String> {
    if auto {
        Ok(None)
    } else {
        Err(message)
    }
}

/// `Ok(None)`: nothing to send (empty, or deliberately skipped).
/// `Err`: something the user should be told, e.g. too large.
async fn read_local(clipboard: &gdk::Clipboard, auto: bool) -> Result<Option<ClipPayload>, String> {
    let formats = clipboard.formats();
    if auto && formats.contain_mime_type("x-kde-passwordManagerHint") {
        return Ok(None);
    }

    // 1. Copied files come first: file managers also offer the path as text.
    if formats.contains_type(gdk::FileList::static_type()) {
        let value = clipboard
            .read_value_future(gdk::FileList::static_type(), glib::Priority::DEFAULT)
            .await
            .map_err(|e| format!("Could not read the copied file: {e}"))?;
        let list = value
            .get::<gdk::FileList>()
            .map_err(|_| "Could not read the copied file.".to_string())?;
        return file_payload(list.files(), auto);
    }

    // 2. Text.
    if formats.contains_type(String::static_type()) {
        match clipboard.read_text_future().await {
            Ok(Some(text)) if !text.is_empty() => {
                return ClipPayload::text(text.as_str(), auto)
                    .map(Some)
                    .map_err(|e| format!("Not synced: {e}"));
            }
            Ok(_) => {}
            Err(e) => return Err(format!("Could not read the clipboard: {e}")),
        }
    }

    // 3. Image.
    if formats.contains_type(gdk::Texture::static_type()) {
        match clipboard.read_texture_future().await {
            Ok(Some(texture)) => return image_payload(&texture, auto).map(Some),
            Ok(None) => {}
            Err(e) => return Err(format!("Could not read the clipboard image: {e}")),
        }
    }

    if formats.mime_types().is_empty() {
        Ok(None)
    } else {
        skip_or_err(
            auto,
            "Nothing to sync: only text and images are supported.".to_string(),
        )
    }
}

/// A single small UTF-8 text file is sent as text; anything else is refused.
fn file_payload(files: Vec<gio::File>, auto: bool) -> Result<Option<ClipPayload>, String> {
    let unsupported = || {
        format!(
            "Files aren't synced, only text and images (text files up to {} KB work).",
            MAX_TEXT_BYTES / 1024
        )
    };
    if files.len() != 1 {
        return skip_or_err(auto, unsupported());
    }
    let Some(path) = files[0].path() else {
        return skip_or_err(auto, unsupported());
    };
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

fn image_payload(texture: &gdk::Texture, auto: bool) -> Result<ClipPayload, String> {
    let png = texture.save_to_png_bytes();
    if png.len() <= MAX_IMAGE_BYTES {
        return ClipPayload::image(png.to_vec(), "image/png", auto)
            .map_err(|e| format!("Not synced: {e}"));
    }
    let jpeg = recompress_jpeg(&png)?;
    ClipPayload::image(jpeg, "image/jpeg", auto).map_err(|e| format!("Not synced: {e}"))
}

/// Re-encodes a too-large PNG as JPEG, lowering quality and then size until
/// it fits. Transparency is lost (JPEG has none).
fn recompress_jpeg(png: &[u8]) -> Result<Vec<u8>, String> {
    use gtk::gdk_pixbuf::{InterpType, Pixbuf};

    let pixbuf = Pixbuf::from_read(std::io::Cursor::new(png.to_vec()))
        .map_err(|e| format!("Could not process the image: {e}"))?;
    let (w, h) = (pixbuf.width() as f64, pixbuf.height() as f64);

    for (scale, quality) in [
        (1.0, "85"),
        (1.0, "70"),
        (0.75, "75"),
        (0.5, "75"),
        (0.35, "70"),
    ] {
        let candidate = if scale < 1.0 {
            match pixbuf.scale_simple(
                ((w * scale) as i32).max(1),
                ((h * scale) as i32).max(1),
                InterpType::Bilinear,
            ) {
                Some(p) => p,
                None => continue,
            }
        } else {
            pixbuf.clone()
        };
        match candidate.save_to_bufferv("jpeg", &[("quality", quality)]) {
            Ok(bytes) if bytes.len() <= MAX_IMAGE_BYTES => return Ok(bytes),
            Ok(_) => continue,
            Err(e) => return Err(format!("Could not compress the image: {e}")),
        }
    }
    Err(format!(
        "That image is too large to sync (limit {} MB).",
        MAX_IMAGE_BYTES / (1024 * 1024)
    ))
}
