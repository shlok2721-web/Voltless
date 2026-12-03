use gtk::prelude::*;
use gtk::{
    gdk, gio, glib, Application, ApplicationWindow, Box as GtkBox, Button, CssProvider, FileDialog,
    HeaderBar, Image, Label, Orientation, ProgressBar, Window as GtkWindow,
};
use std::cell::RefCell;
use std::path::PathBuf;
use std::rc::Rc;
use tokio::sync::mpsc;

mod bluetooth;
mod controller;
mod discovery;
mod identity;
mod keyring;
mod protocol;
mod settings;
mod transfer;
mod wifi;
mod wifi_control;

use controller::{AppCommand, UiEvent};

/// Application-wide stylesheet. Kept deliberately small and theme-friendly:
/// no hard-coded background colors, so it still looks correct under light,
/// dark and high-contrast system themes.
const STYLE_CSS: &str = "
.voltless-card {
    border: 1px solid alpha(currentColor, 0.15);
    border-radius: 12px;
    padding: 12px;
}
.voltless-dropzone {
    border: 2px dashed alpha(currentColor, 0.25);
    border-radius: 12px;
    padding: 16px;
}
.voltless-dropzone.drag-active {
    border-color: #3584e4;
    background-color: alpha(#3584e4, 0.08);
}
.voltless-subtitle {
    opacity: 0.7;
    font-size: 90%;
}
.voltless-percent {
    min-width: 3.2em;
    font-feature-settings: \"tnum\";
}
.voltless-status-ok {
    color: #26a269;
}
.voltless-status-error {
    color: #e01b24;
}
";

/// The app icon (same artwork as the Android launcher icon), compiled into
/// the binary so it is always available regardless of install location.
const ICON_PNG: &[u8] = include_bytes!("../assets/voltless.png");
const ICON_NAME: &str = "voltless";

/// Writes the embedded icon to a private temp dir, registers that dir as an
/// icon search path and makes it the default icon for every window.
fn install_icon() {
    let dir = std::env::temp_dir().join(format!("voltless-icons-{}", std::process::id()));
    if std::fs::create_dir_all(&dir).is_err() {
        return;
    }
    let file = dir.join(format!("{ICON_NAME}.png"));
    if std::fs::write(&file, ICON_PNG).is_err() {
        return;
    }
    if let Some(display) = gdk::Display::default() {
        gtk::IconTheme::for_display(&display).add_search_path(&dir);
    }
    gtk::Window::set_default_icon_name(ICON_NAME);
}

fn main() -> glib::ExitCode {
    let app = Application::builder()
        .application_id("dev.local.airdrop-lan")
        .build();

    app.connect_activate(|app| {
        load_css();
        install_icon();
        build_ui(app);
    });
    app.run()
}

/// Installs the application stylesheet for the default display. Safe to
/// call more than once; later calls just re-register the same provider.
fn load_css() {
    let provider = CssProvider::new();
    provider.load_from_data(STYLE_CSS);
    if let Some(display) = gdk::Display::default() {
        gtk::style_context_add_provider_for_display(
            &display,
            &provider,
            gtk::STYLE_PROVIDER_PRIORITY_APPLICATION,
        );
    }
}

/// Small helper to build a `GtkBox` row containing a symbolic icon followed
/// by a label. Used for the device-status row and inside buttons so icon
/// and text stay vertically aligned.
fn icon_label_row(icon_name: &str, text: &str, spacing: i32) -> (GtkBox, Image, Label) {
    let row = GtkBox::new(Orientation::Horizontal, spacing);
    let icon = Image::from_icon_name(icon_name);
    let label = Label::new(Some(text));
    row.append(&icon);
    row.append(&label);
    (row, icon, label)
}

/// Picks a symbolic icon name for a device-status string coming from the
/// controller. This is purely cosmetic UI feedback; the controller never
/// sends icon names itself.
fn status_icon_name(status: &str) -> &'static str {
    let lower = status.to_lowercase();
    if lower.contains("fail") || lower.contains("error") || lower.contains("no paired") {
        "dialog-warning-symbolic"
    } else if lower.contains("paired") || lower.contains("connected") {
        "bluetooth-active-symbolic"
    } else {
        "content-loading-symbolic"
    }
}

fn build_ui(app: &Application) {
    let (cmd_tx, cmd_rx) = mpsc::unbounded_channel::<AppCommand>();
    let (ui_tx, mut ui_rx) = mpsc::unbounded_channel::<UiEvent>();

    // The async backend (Bluetooth/Wi-Fi/transfer) runs on its own thread
    // with its own Tokio runtime, so it never blocks GTK's single-threaded
    // main loop. All cross-thread traffic goes through the two mpsc channels
    // above.
    std::thread::spawn(move || {
        let rt = tokio::runtime::Runtime::new().expect("failed to start Tokio runtime");
        rt.block_on(controller::run_controller(cmd_rx, ui_tx));
    });

    let window = ApplicationWindow::builder()
        .application(app)
        .title("Voltless")
        .default_width(420)
        .default_height(320)
        .build();

    // --- Header bar: app title/subtitle on the left, settings on the right.
    let header = HeaderBar::new();
    let title_box = GtkBox::new(Orientation::Vertical, 0);
    title_box.set_valign(gtk::Align::Center);
    let title_label = Label::new(Some("Voltless"));
    title_label.add_css_class("heading");
    let subtitle_label = Label::new(Some("Bluetooth-paired Wi-Fi transfer"));
    subtitle_label.add_css_class("voltless-subtitle");
    title_box.append(&title_label);
    title_box.append(&subtitle_label);
    header.set_title_widget(Some(&title_box));

    let settings_btn = Button::from_icon_name("preferences-system-symbolic");
    settings_btn.set_tooltip_text(Some("Settings"));
    header.pack_end(&settings_btn);
    window.set_titlebar(Some(&header));

    // --- Root layout.
    let root = GtkBox::new(Orientation::Vertical, 12);
    root.set_margin_top(16);
    root.set_margin_bottom(16);
    root.set_margin_start(16);
    root.set_margin_end(16);

    // --- File drop zone card: pick a file by button click or drag-and-drop.
    let dropzone = GtkBox::new(Orientation::Vertical, 8);
    dropzone.add_css_class("voltless-dropzone");
    dropzone.set_valign(gtk::Align::Center);

    let (pick_content, pick_icon, _pick_text) =
        icon_label_row("document-open-symbolic", "Choose File", 8);
    pick_icon.set_pixel_size(16);
    let pick_btn = Button::new();
    pick_btn.set_child(Some(&pick_content));
    pick_btn.set_halign(gtk::Align::Center);

    let file_label = Label::new(Some("No file selected"));
    file_label.set_wrap(true);
    file_label.set_justify(gtk::Justification::Center);
    file_label.add_css_class("voltless-subtitle");

    let hint_label = Label::new(Some("or drag a file here"));
    hint_label.add_css_class("voltless-subtitle");

    dropzone.append(&pick_btn);
    dropzone.append(&file_label);
    dropzone.append(&hint_label);
    root.append(&dropzone);

    // --- Device status card.
    let device_card = GtkBox::new(Orientation::Horizontal, 8);
    device_card.add_css_class("voltless-card");
    let (device_row, device_icon, device_label) =
        icon_label_row("content-loading-symbolic", "Checking paired device...", 8);
    device_icon.set_pixel_size(16);
    device_card.append(&device_row);
    root.append(&device_card);

    // --- Progress + status.
    let progress_row = GtkBox::new(Orientation::Horizontal, 8);
    let progress = ProgressBar::new();
    progress.set_hexpand(true);
    progress.set_valign(gtk::Align::Center);
    let percent_label = Label::new(Some("0%"));
    percent_label.add_css_class("voltless-percent");
    progress_row.append(&progress);
    progress_row.append(&percent_label);
    root.append(&progress_row);

    let status_label = Label::new(Some(""));
    status_label.set_wrap(true);
    status_label.set_xalign(0.0);
    root.append(&status_label);

    // --- Primary actions.
    let btn_row = GtkBox::new(Orientation::Horizontal, 8);
    btn_row.set_homogeneous(true);

    let (send_content, _send_icon, _send_text) =
        icon_label_row("document-send-symbolic", "Send", 6);
    let send_btn = Button::new();
    send_btn.set_child(Some(&send_content));
    send_btn.add_css_class("suggested-action");
    send_btn.set_sensitive(false);

    let (cancel_content, _cancel_icon, _cancel_text) =
        icon_label_row("process-stop-symbolic", "Cancel", 6);
    let cancel_btn = Button::new();
    cancel_btn.set_child(Some(&cancel_content));
    cancel_btn.add_css_class("destructive-action");
    cancel_btn.set_sensitive(false);

    btn_row.append(&send_btn);
    btn_row.append(&cancel_btn);
    root.append(&btn_row);

    window.set_child(Some(&root));

    let selected_file: Rc<RefCell<Option<PathBuf>>> = Rc::new(RefCell::new(None));

    // Shared logic for "a file was picked", used by both the file dialog
    // and drag-and-drop so the two paths can't drift apart.
    let apply_picked_file = {
        let selected_file = selected_file.clone();
        let file_label = file_label.clone();
        let send_btn = send_btn.clone();
        move |path: PathBuf| {
            let size = std::fs::metadata(&path).map(|m| m.len()).unwrap_or(0);
            let name = path
                .file_name()
                .map(|n| n.to_string_lossy().to_string())
                .unwrap_or_default();
            file_label.set_text(&format!("{} ({})", name, human_size(size)));
            *selected_file.borrow_mut() = Some(path);
            send_btn.set_sensitive(true);
        }
    };

    {
        let window = window.clone();
        let apply_picked_file = apply_picked_file.clone();
        pick_btn.connect_clicked(move |_| {
            let dialog = FileDialog::builder().title("Select a file to send").build();
            let apply_picked_file = apply_picked_file.clone();
            dialog.open(Some(&window), gio::Cancellable::NONE, move |res| {
                if let Ok(file) = res {
                    if let Some(path) = file.path() {
                        apply_picked_file(path);
                    }
                }
            });
        });
    }

    // Drag-and-drop a file straight onto the drop zone.
    {
        let drop_target = gtk::DropTarget::new(gdk::FileList::static_type(), gdk::DragAction::COPY);
        let dropzone_for_enter = dropzone.clone();
        drop_target.connect_enter(move |_, _, _| {
            dropzone_for_enter.add_css_class("drag-active");
            gdk::DragAction::COPY
        });
        let dropzone_for_leave = dropzone.clone();
        drop_target.connect_leave(move |_| {
            dropzone_for_leave.remove_css_class("drag-active");
        });
        let dropzone_for_drop = dropzone.clone();
        let apply_picked_file = apply_picked_file.clone();
        drop_target.connect_drop(move |_, value, _, _| {
            dropzone_for_drop.remove_css_class("drag-active");
            if let Ok(file_list) = value.get::<gdk::FileList>() {
                if let Some(file) = file_list.files().into_iter().next() {
                    if let Some(path) = file.path() {
                        apply_picked_file(path);
                        return true;
                    }
                }
            }
            false
        });
        dropzone.add_controller(drop_target);
    }

    {
        let cmd_tx = cmd_tx.clone();
        let selected_file = selected_file.clone();
        let send_btn_for_callback = send_btn.clone();
        let cancel_btn = cancel_btn.clone();
        send_btn.connect_clicked(move |_| {
            let path = selected_file.borrow().clone();
            if let Some(path) = path {
                let _ = cmd_tx.send(AppCommand::SendFile(path));
                send_btn_for_callback.set_sensitive(false);
                cancel_btn.set_sensitive(true);
            }
        });
    }

    {
        let cmd_tx = cmd_tx.clone();
        cancel_btn.connect_clicked(move |_| {
            let _ = cmd_tx.send(AppCommand::CancelTransfer);
        });
    }

    {
        let cmd_tx = cmd_tx.clone();
        let window = window.clone();
        settings_btn.connect_clicked(move |_| {
            open_settings_dialog(&window, cmd_tx.clone());
        });
    }

    // Drain backend events on the GTK main thread and update widgets.
    let progress_c = progress.clone();
    let percent_c = percent_label.clone();
    let status_c = status_label.clone();
    let device_icon_c = device_icon.clone();
    let device_c = device_label.clone();
    let send_btn_c = send_btn.clone();
    let cancel_btn_c = cancel_btn.clone();
    glib::spawn_future_local(async move {
        while let Some(event) = ui_rx.recv().await {
            match event {
                UiEvent::DeviceStatus(s) => {
                    device_icon_c.set_icon_name(Some(status_icon_name(&s)));
                    device_c.set_text(&s);
                }
                UiEvent::Progress(p) => {
                    progress_c.set_fraction(p);
                    percent_c.set_text(&format!("{:.0}%", (p * 100.0).clamp(0.0, 100.0)));
                    // Covers incoming (Android-initiated) transfers too:
                    // those never go through the Send button's click
                    // handler, so this is the only reliable point at which
                    // we know *some* transfer -- in either direction -- is
                    // now actively moving bytes and should be cancellable.
                    send_btn_c.set_sensitive(false);
                    cancel_btn_c.set_sensitive(true);
                }
                UiEvent::Status(s) => {
                    status_c.remove_css_class("voltless-status-ok");
                    status_c.remove_css_class("voltless-status-error");
                    status_c.set_text(&s);
                }
                UiEvent::TransferFinished { ok, message } => {
                    status_c.remove_css_class("voltless-status-ok");
                    status_c.remove_css_class("voltless-status-error");
                    status_c.add_css_class(if ok {
                        "voltless-status-ok"
                    } else {
                        "voltless-status-error"
                    });
                    status_c.set_text(&message);
                    progress_c.set_fraction(if ok { 1.0 } else { 0.0 });
                    percent_c.set_text(if ok { "100%" } else { "0%" });
                    send_btn_c.set_sensitive(true);
                    cancel_btn_c.set_sensitive(false);
                }
            }
        }
    });

    window.present();
}

fn open_settings_dialog(parent: &ApplicationWindow, cmd_tx: mpsc::UnboundedSender<AppCommand>) {
    // GtkDialog was deprecated in GTK 4.10; use a modal GtkWindow instead.
    let settings_window = GtkWindow::builder()
        .title("Settings")
        .transient_for(parent)
        .modal(true)
        .default_width(420)
        .build();

    let header = HeaderBar::new();
    header.set_show_title_buttons(true);
    settings_window.set_titlebar(Some(&header));

    let box_ = GtkBox::new(Orientation::Vertical, 10);
    box_.set_margin_top(16);
    box_.set_margin_bottom(16);
    box_.set_margin_start(16);
    box_.set_margin_end(16);

    let info_label = Label::new(Some("Paired device status is shown on the main window."));
    info_label.set_wrap(true);
    info_label.add_css_class("voltless-subtitle");
    box_.append(&info_label);

    let cfg = settings::load();

    // --- Phone Bluetooth address (manual override for discovery).
    let mac_title = Label::new(Some("Phone Bluetooth address"));
    mac_title.set_xalign(0.0);
    box_.append(&mac_title);
    let mac_row = GtkBox::new(Orientation::Horizontal, 6);
    let mac_entry = gtk::Entry::new();
    mac_entry.set_hexpand(true);
    mac_entry.set_placeholder_text(Some("AA:BB:CC:DD:EE:FF"));
    if let Some(mac) = &cfg.bt_mac {
        mac_entry.set_text(mac);
    }
    let mac_save = Button::with_label("Save");
    mac_row.append(&mac_entry);
    mac_row.append(&mac_save);
    box_.append(&mac_row);
    let mac_hint = Label::new(Some(
        "Use this if the phone isn't found automatically. Find it in Android: Settings > About phone > Bluetooth address.",
    ));
    mac_hint.set_wrap(true);
    mac_hint.set_xalign(0.0);
    mac_hint.add_css_class("voltless-subtitle");
    box_.append(&mac_hint);

    // --- Where received files are saved.
    let dir_title = Label::new(Some("Save received files to"));
    dir_title.set_xalign(0.0);
    dir_title.set_margin_top(6);
    box_.append(&dir_title);
    let dir_label = Label::new(Some(&settings::save_dir().to_string_lossy()));
    dir_label.set_xalign(0.0);
    dir_label.set_wrap(true);
    dir_label.set_selectable(true);
    dir_label.add_css_class("voltless-subtitle");
    box_.append(&dir_label);
    let dir_row = GtkBox::new(Orientation::Horizontal, 6);
    let dir_choose = Button::with_label("Choose folder…");
    let dir_reset = Button::with_label("Reset to Downloads");
    dir_row.append(&dir_choose);
    dir_row.append(&dir_reset);
    box_.append(&dir_row);

    {
        let cmd_tx = cmd_tx.clone();
        let mac_entry = mac_entry.clone();
        mac_save.connect_clicked(move |_| {
            let _ = cmd_tx.send(AppCommand::SetBluetoothMac(mac_entry.text().to_string()));
        });
    }
    {
        let cmd_tx = cmd_tx.clone();
        let dir_label = dir_label.clone();
        let parent = settings_window.clone();
        dir_choose.connect_clicked(move |_| {
            let dialog = FileDialog::builder().title("Choose a save folder").build();
            let cmd_tx = cmd_tx.clone();
            let dir_label = dir_label.clone();
            dialog.select_folder(Some(&parent), gio::Cancellable::NONE, move |res| {
                if let Ok(file) = res {
                    if let Some(path) = file.path() {
                        dir_label.set_text(&path.to_string_lossy());
                        let _ = cmd_tx.send(AppCommand::SetSaveDir(Some(path)));
                    }
                }
            });
        });
    }
    {
        let cmd_tx = cmd_tx.clone();
        let dir_label = dir_label.clone();
        dir_reset.connect_clicked(move |_| {
            dir_label.set_text(&settings::default_save_dir().to_string_lossy());
            let _ = cmd_tx.send(AppCommand::SetSaveDir(None));
        });
    }

    let (reconnect_content, _reconnect_icon, _reconnect_text) =
        icon_label_row("view-refresh-symbolic", "Reconnect", 6);
    let reconnect_btn = Button::new();
    reconnect_btn.set_child(Some(&reconnect_content));

    let (forget_content, _forget_icon, _forget_text) =
        icon_label_row("edit-delete-symbolic", "Forget Device", 6);
    let forget_btn = Button::new();
    forget_btn.set_child(Some(&forget_content));
    forget_btn.add_css_class("destructive-action");

    let radios_btn = Button::with_label("Turn on Wi-Fi & Bluetooth");

    box_.append(&radios_btn);
    box_.append(&reconnect_btn);
    box_.append(&forget_btn);
    settings_window.set_child(Some(&box_));

    {
        let cmd_tx = cmd_tx.clone();
        reconnect_btn.connect_clicked(move |_| {
            let _ = cmd_tx.send(AppCommand::Reconnect);
        });
    }
    {
        let cmd_tx = cmd_tx.clone();
        radios_btn.connect_clicked(move |_| {
            let _ = cmd_tx.send(AppCommand::EnableRadios);
        });
    }
    {
        let cmd_tx = cmd_tx.clone();
        forget_btn.connect_clicked(move |_| {
            let _ = cmd_tx.send(AppCommand::Forget);
        });
    }

    settings_window.present();
}

fn human_size(bytes: u64) -> String {
    const UNITS: [&str; 5] = ["B", "KB", "MB", "GB", "TB"];
    let mut size = bytes as f64;
    let mut unit = 0;
    while size >= 1024.0 && unit < UNITS.len() - 1 {
        size /= 1024.0;
        unit += 1;
    }
    format!("{:.1} {}", size, UNITS[unit])
}
