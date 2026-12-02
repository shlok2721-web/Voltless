use gtk::prelude::*;
use gtk::{
    glib, Application, ApplicationWindow, Box as GtkBox, Button, FileDialog, Label, Orientation,
    ProgressBar, Window as GtkWindow,
};
use std::cell::RefCell;
use std::path::PathBuf;
use std::rc::Rc;
use tokio::sync::mpsc;

mod bluetooth;
mod controller;
mod keyring;
mod protocol;
mod transfer;
mod wifi;

use controller::{AppCommand, UiEvent};

fn main() -> glib::ExitCode {
    let app = Application::builder()
        .application_id("dev.local.airdrop-lan")
        .build();

    app.connect_activate(build_ui);
    app.run()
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
        .title("Wi-Fi Drop")
        .default_width(380)
        .default_height(240)
        .build();

    let root = GtkBox::new(Orientation::Vertical, 8);
    root.set_margin_top(12);
    root.set_margin_bottom(12);
    root.set_margin_start(12);
    root.set_margin_end(12);

    let file_label = Label::new(Some("No file selected"));
    file_label.set_wrap(true);
    let pick_btn = Button::with_label("Choose File");
    let device_label = Label::new(Some("Checking paired device..."));
    let status_label = Label::new(Some(""));
    status_label.set_wrap(true);
    let progress = ProgressBar::new();
    let send_btn = Button::with_label("Send");
    send_btn.set_sensitive(false);
    let cancel_btn = Button::with_label("Cancel");
    cancel_btn.set_sensitive(false);
    let settings_btn = Button::with_label("Settings");

    let btn_row = GtkBox::new(Orientation::Horizontal, 6);
    btn_row.append(&send_btn);
    btn_row.append(&cancel_btn);
    btn_row.append(&settings_btn);

    root.append(&pick_btn);
    root.append(&file_label);
    root.append(&device_label);
    root.append(&progress);
    root.append(&status_label);
    root.append(&btn_row);

    window.set_child(Some(&root));

    let selected_file: Rc<RefCell<Option<PathBuf>>> = Rc::new(RefCell::new(None));

    {
        let selected_file = selected_file.clone();
        let file_label = file_label.clone();
        let send_btn = send_btn.clone();
        let window = window.clone();
        pick_btn.connect_clicked(move |_| {
            let dialog = FileDialog::builder().title("Select a file to send").build();
            let selected_file = selected_file.clone();
            let file_label = file_label.clone();
            let send_btn = send_btn.clone();
            dialog.open(Some(&window), gtk::gio::Cancellable::NONE, move |res| {
                if let Ok(file) = res {
                    if let Some(path) = file.path() {
                        let size = std::fs::metadata(&path).map(|m| m.len()).unwrap_or(0);
                        let name = path
                            .file_name()
                            .map(|n| n.to_string_lossy().to_string())
                            .unwrap_or_default();
                        file_label.set_text(&format!("{} ({})", name, human_size(size)));
                        *selected_file.borrow_mut() = Some(path);
                        send_btn.set_sensitive(true);
                    }
                }
            });
        });
    }

    {
        let cmd_tx = cmd_tx.clone();
        let selected_file = selected_file.clone();
        let send_btn = send_btn.clone();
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
    let status_c = status_label.clone();
    let device_c = device_label.clone();
    let send_btn_c = send_btn.clone();
    let cancel_btn_c = cancel_btn.clone();
    glib::spawn_future_local(async move {
        while let Some(event) = ui_rx.recv().await {
            match event {
                UiEvent::DeviceStatus(s) => device_c.set_text(&s),
                UiEvent::Progress(p) => progress_c.set_fraction(p),
                UiEvent::Status(s) => status_c.set_text(&s),
                UiEvent::TransferFinished { ok, message } => {
                    status_c.set_text(&message);
                    progress_c.set_fraction(if ok { 1.0 } else { 0.0 });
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
        .default_width(320)
        .build();

    let box_ = GtkBox::new(Orientation::Vertical, 8);
    box_.set_margin_top(12);
    box_.set_margin_bottom(12);
    box_.set_margin_start(12);
    box_.set_margin_end(12);

    box_.append(&Label::new(Some(
        "Paired device status is shown on the main window.",
    )));

    let reconnect_btn = Button::with_label("Reconnect");
    let forget_btn = Button::with_label("Forget Device");
    let close_btn = Button::with_label("Close");
    box_.append(&reconnect_btn);
    box_.append(&forget_btn);
    box_.append(&close_btn);
    settings_window.set_child(Some(&box_));

    {
        let cmd_tx = cmd_tx.clone();
        reconnect_btn.connect_clicked(move |_| {
            let _ = cmd_tx.send(AppCommand::Reconnect);
        });
    }
    {
        let cmd_tx = cmd_tx.clone();
        forget_btn.connect_clicked(move |_| {
            let _ = cmd_tx.send(AppCommand::Forget);
        });
    }
    {
        let settings_window = settings_window.clone();
        close_btn.connect_clicked(move |_| settings_window.close());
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
