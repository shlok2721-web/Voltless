use gtk::prelude::*;
use gtk::{
    gdk, gio, glib, Application, ApplicationWindow, Box as GtkBox, Button, CssProvider, FileDialog,
    HeaderBar, Image, Label, Orientation, ProgressBar, ScrolledWindow, Window as GtkWindow,
};
use std::cell::{Cell, RefCell};
use std::path::PathBuf;
use std::rc::Rc;
use tokio::sync::mpsc;

mod bluetooth;
mod clipboard;
mod clipsync;
mod controller;
mod daemon;
mod discovery;
mod identity;
mod instance;
mod keyring;
mod protocol;
mod settings;
mod transfer;
mod wifi;
mod wifi_control;

use controller::{AppCommand, UiEvent};

// ---------------------------------------------------------------------------
// Visual design
//
// A quiet, Swiss-minimal look with a macOS-like finish: graphite (or
// porcelain) gradient window, soft glass cards with hairline borders, large
// radii, pill buttons, tiny tracked micro-labels and one thin glowing
// signal-blue progress line.
//
// Colors are defined as named GTK colors (`@vl_*`) generated for either the
// light or the dark palette, so the stylesheet below stays palette-agnostic.
// The palette is re-evaluated whenever the system theme flips light/dark.
// ---------------------------------------------------------------------------

/// Dark palette (default look): neutral black and abyss black, silver-white accent.
const PALETTE_DARK: &str = "
@define-color vl_bg_top #161616;
@define-color vl_bg #050505;
@define-color vl_aura rgba(255, 255, 255, 0.055);
@define-color vl_card rgba(255, 255, 255, 0.04);
@define-color vl_card_solid #121212;
@define-color vl_sheen rgba(255, 255, 255, 0.035);
@define-color vl_hilite rgba(255, 255, 255, 0.07);
@define-color vl_fg #f1f1ef;
@define-color vl_fg2 rgba(241, 241, 239, 0.60);
@define-color vl_fg3 rgba(241, 241, 239, 0.38);
@define-color vl_border rgba(255, 255, 255, 0.08);
@define-color vl_border_strong rgba(255, 255, 255, 0.16);
@define-color vl_shadow rgba(0, 0, 0, 0.65);
@define-color vl_ctrl rgba(255, 255, 255, 0.06);
@define-color vl_ctrl_hover rgba(255, 255, 255, 0.11);
@define-color vl_ctrl_press rgba(255, 255, 255, 0.04);
@define-color vl_primary #f1f1ef;
@define-color vl_primary_hover #ffffff;
@define-color vl_primary_press #d2d2cf;
@define-color vl_on_primary #050505;
@define-color vl_accent #d6d6d2;
@define-color vl_accent2 #ffffff;
@define-color vl_accent_tint rgba(255, 255, 255, 0.07);
@define-color vl_glow rgba(255, 255, 255, 0.38);
@define-color vl_ok #7ccf9c;
@define-color vl_ok_tint rgba(124, 207, 156, 0.13);
@define-color vl_warn #e8b66b;
@define-color vl_warn_tint rgba(232, 182, 107, 0.13);
@define-color vl_danger #ef7d7d;
@define-color vl_danger_tint rgba(239, 125, 125, 0.13);
@define-color vl_neutral_tint rgba(255, 255, 255, 0.06);
@define-color vl_track rgba(255, 255, 255, 0.10);
@define-color vl_disabled_bg rgba(255, 255, 255, 0.05);
@define-color vl_disabled_fg rgba(255, 255, 255, 0.28);
@define-color vl_tooltip #0b0b0b;
";

/// Light palette: warm cream with ink-brown text.
const PALETTE_LIGHT: &str = "
@define-color vl_bg_top #faf6ee;
@define-color vl_bg #ece5d6;
@define-color vl_aura rgba(255, 255, 255, 0.70);
@define-color vl_card rgba(255, 253, 248, 0.82);
@define-color vl_card_solid #fffdf8;
@define-color vl_sheen rgba(255, 255, 255, 0.55);
@define-color vl_hilite rgba(255, 255, 255, 0.95);
@define-color vl_fg #1d1b17;
@define-color vl_fg2 rgba(29, 27, 23, 0.62);
@define-color vl_fg3 rgba(29, 27, 23, 0.40);
@define-color vl_border rgba(60, 45, 20, 0.10);
@define-color vl_border_strong rgba(60, 45, 20, 0.20);
@define-color vl_shadow rgba(70, 50, 20, 0.18);
@define-color vl_ctrl rgba(60, 45, 20, 0.06);
@define-color vl_ctrl_hover rgba(60, 45, 20, 0.10);
@define-color vl_ctrl_press rgba(60, 45, 20, 0.04);
@define-color vl_primary #1d1b17;
@define-color vl_primary_hover #36322b;
@define-color vl_primary_press #000000;
@define-color vl_on_primary #faf6ee;
@define-color vl_accent #2b2822;
@define-color vl_accent2 #9a9081;
@define-color vl_accent_tint rgba(60, 45, 20, 0.07);
@define-color vl_glow rgba(60, 45, 20, 0.20);
@define-color vl_ok #2f7d57;
@define-color vl_ok_tint rgba(47, 125, 87, 0.11);
@define-color vl_warn #a86a10;
@define-color vl_warn_tint rgba(168, 106, 16, 0.12);
@define-color vl_danger #b8402f;
@define-color vl_danger_tint rgba(184, 64, 47, 0.10);
@define-color vl_neutral_tint rgba(60, 45, 20, 0.06);
@define-color vl_track rgba(60, 45, 20, 0.12);
@define-color vl_disabled_bg rgba(60, 45, 20, 0.06);
@define-color vl_disabled_fg rgba(29, 27, 23, 0.32);
@define-color vl_tooltip #1d1b17;
";

/// Palette-agnostic stylesheet; every color comes from the `@vl_*` names above.
const STYLE_CSS: &str = "
/* ---- Window & title bar ------------------------------------------------ */
window.voltless-window {
    background-color: @vl_bg;
    background-image: radial-gradient(ellipse at 50% -8%, @vl_aura 0%, transparent 55%),
                      linear-gradient(180deg, @vl_bg_top 0%, @vl_bg 75%);
    color: @vl_fg;
    font-family: \"SF Pro Display\", \"SF Pro Text\", \"Inter\", \"Helvetica Neue\", \"Noto Sans\", \"Cantarell\", sans-serif;
    font-size: 13px;
}
headerbar.voltless-titlebar {
    background-color: transparent;
    background-image: none;
    color: @vl_fg;
    border: none;
    box-shadow: none;
    min-height: 52px;
    padding: 0 8px;
}
headerbar.voltless-titlebar windowcontrols button {
    border-radius: 999px;
    background-image: none;
    box-shadow: none;
}
.voltless-app-title {
    font-size: 12px;
    font-weight: 500;
    letter-spacing: 3px;
}

/* ---- Typography -------------------------------------------------------- */
.voltless-title {
    font-size: 17px;
    font-weight: 500;
    letter-spacing: -0.2px;
}
.voltless-strong {
    font-weight: 500;
}
.voltless-secondary {
    color: @vl_fg2;
}
.voltless-caption {
    color: @vl_fg2;
    font-size: 12px;
}
.voltless-micro {
    color: @vl_fg3;
    font-size: 10px;
    font-weight: 600;
    letter-spacing: 2px;
}
.voltless-section {
    color: @vl_fg3;
    font-size: 10px;
    font-weight: 600;
    letter-spacing: 2px;
    margin: 10px 6px 0 6px;
}
.voltless-percent {
    min-width: 3.4em;
    font-size: 22px;
    font-weight: 300;
    letter-spacing: -0.5px;
    font-feature-settings: \"tnum\";
}
.voltless-status {
    color: @vl_fg2;
}
.voltless-status-ok {
    color: @vl_ok;
}
.voltless-status-error {
    color: @vl_danger;
}

/* ---- Surfaces ---------------------------------------------------------- */
.voltless-card {
    background-color: @vl_card;
    border: 1px solid @vl_border;
    border-radius: 18px;
    padding: 18px 20px;
    background-image: linear-gradient(180deg, @vl_sheen 0%, transparent 70%);
    box-shadow: inset 0 1px 0 @vl_hilite, 0 12px 28px -14px @vl_shadow;
}
.voltless-group {
    background-color: @vl_card;
    border: 1px solid @vl_border;
    border-radius: 16px;
    background-image: linear-gradient(180deg, @vl_sheen 0%, transparent 70%);
    box-shadow: inset 0 1px 0 @vl_hilite, 0 12px 28px -14px @vl_shadow;
}
.voltless-row {
    padding: 16px 18px;
}
.voltless-row:not(:first-child) {
    border-top: 1px solid @vl_border;
}

/* ---- Drop zone --------------------------------------------------------- */
.voltless-dropzone {
    background-color: @vl_card;
    background-image: radial-gradient(circle at 50% 0%, @vl_accent_tint 0%, transparent 62%);
    border: 1px solid @vl_border;
    border-radius: 22px;
    padding: 28px 20px;
    box-shadow: inset 0 1px 0 @vl_hilite, 0 16px 36px -18px @vl_shadow;
    transition: background-color 200ms ease, border-color 200ms ease;
}
.voltless-dropzone.has-file {
    border-color: @vl_border_strong;
}
.voltless-dropzone.drag-active {
    border-color: @vl_accent;
    background-color: @vl_accent_tint;
    box-shadow: 0 0 0 4px @vl_accent_tint;
}
.voltless-dropzone.drag-active .voltless-badge.large {
    box-shadow: 0 0 36px -2px @vl_glow;
}

/* ---- Round icon badges ------------------------------------------------- */
.voltless-badge {
    min-width: 40px;
    min-height: 40px;
    border-radius: 999px;
    background-color: @vl_neutral_tint;
    border: 1px solid @vl_border;
    color: @vl_fg2;
}
.voltless-badge.large {
    min-width: 64px;
    min-height: 64px;
    background-color: @vl_card;
    border: 1px solid @vl_border_strong;
    color: @vl_accent;
    box-shadow: inset 0 1px 0 @vl_hilite, 0 0 30px -6px @vl_glow;
}
.voltless-badge.ok {
    background-color: @vl_ok_tint;
    border-color: transparent;
    color: @vl_ok;
}
.voltless-badge.warn {
    background-color: @vl_warn_tint;
    border-color: transparent;
    color: @vl_warn;
}
.voltless-badge.busy {
    background-color: @vl_neutral_tint;
    color: @vl_fg2;
}

/* ---- Buttons ----------------------------------------------------------- */
button.voltless-btn {
    min-height: 38px;
    padding: 0 22px;
    border-radius: 999px;
    background-image: none;
    background-color: @vl_ctrl;
    color: @vl_fg;
    border: 1px solid @vl_border;
    box-shadow: inset 0 1px 0 @vl_hilite;
    font-weight: 500;
    transition: background-color 160ms ease, box-shadow 160ms ease, color 160ms ease;
}
button.voltless-btn:hover {
    background-color: @vl_ctrl_hover;
}
button.voltless-btn:active {
    background-color: @vl_ctrl_press;
}
button.voltless-btn:focus-visible {
    outline: 2px solid @vl_accent;
    outline-offset: 2px;
}
button.voltless-btn:disabled {
    background-color: @vl_disabled_bg;
    border-color: transparent;
    color: @vl_disabled_fg;
    box-shadow: none;
}

button.voltless-btn.accent {
    background-color: @vl_primary;
    border-color: transparent;
    color: @vl_on_primary;
    font-weight: 600;
    box-shadow: inset 0 1px 0 rgba(255, 255, 255, 0.35), 0 6px 16px -8px @vl_shadow;
}
button.voltless-btn.accent:hover {
    background-color: @vl_primary_hover;
    box-shadow: inset 0 1px 0 rgba(255, 255, 255, 0.45), 0 8px 22px -6px @vl_glow;
}
button.voltless-btn.accent:active {
    background-color: @vl_primary_press;
}
button.voltless-btn.accent:disabled {
    background-color: @vl_disabled_bg;
    color: @vl_disabled_fg;
    box-shadow: none;
}

button.voltless-btn.danger {
    color: @vl_danger;
}
button.voltless-btn.danger:hover {
    background-color: @vl_danger_tint;
}
button.voltless-btn.danger:disabled {
    color: @vl_disabled_fg;
}

button.voltless-btn.subtle {
    background-color: transparent;
    border-color: transparent;
    box-shadow: none;
    color: @vl_fg2;
}
button.voltless-btn.subtle:hover {
    background-color: @vl_ctrl;
    color: @vl_fg;
}

button.voltless-icon-btn {
    min-width: 36px;
    min-height: 36px;
    padding: 0;
    border-radius: 999px;
    background-image: none;
    background-color: transparent;
    color: @vl_fg2;
    border: none;
    box-shadow: none;
}
button.voltless-icon-btn:hover {
    background-color: @vl_ctrl;
    color: @vl_fg;
}
button.voltless-icon-btn:active {
    background-color: @vl_ctrl_press;
}
button.voltless-icon-btn:focus-visible {
    outline: 2px solid @vl_accent;
    outline-offset: -2px;
}

/* ---- Text entry -------------------------------------------------------- */
entry.voltless-entry {
    min-height: 38px;
    padding: 0 14px;
    border-radius: 12px;
    background-color: @vl_ctrl;
    color: @vl_fg;
    border: 1px solid @vl_border;
    box-shadow: inset 0 1px 2px @vl_shadow;
    outline: none;
    font-feature-settings: \"tnum\";
    transition: border-color 160ms ease, box-shadow 160ms ease;
}
entry.voltless-entry placeholder {
    color: @vl_fg3;
}
entry.voltless-entry selection,
label selection {
    background-color: @vl_accent_tint;
    color: @vl_fg;
}
entry.voltless-entry:focus-within {
    border-color: @vl_border_strong;
    box-shadow: inset 0 1px 2px @vl_shadow, 0 0 0 3px @vl_accent_tint;
}

/* ---- Segmented control (appearance switch) ------------------------------ */
.voltless-segmented {
    background-color: @vl_ctrl;
    border: 1px solid @vl_border;
    border-radius: 999px;
    padding: 3px;
    box-shadow: inset 0 1px 2px @vl_shadow;
}
.voltless-segmented button {
    min-height: 32px;
    padding: 0 18px;
    border-radius: 999px;
    border: none;
    background-image: none;
    background-color: transparent;
    box-shadow: none;
    color: @vl_fg2;
    font-weight: 500;
    transition: background-color 160ms ease, color 160ms ease;
}
.voltless-segmented button:hover {
    color: @vl_fg;
}
.voltless-segmented button:checked {
    background-color: @vl_primary;
    color: @vl_on_primary;
    box-shadow: 0 2px 8px -2px @vl_shadow;
}
.voltless-segmented button:focus-visible {
    outline: 2px solid @vl_accent;
    outline-offset: 1px;
}

/* ---- Scrollbars & tooltips --------------------------------------------- */
scrollbar {
    background: transparent;
}
scrollbar slider {
    min-width: 4px;
    min-height: 4px;
    border-radius: 999px;
    border: 3px solid transparent;
    background-color: @vl_border_strong;
    background-clip: padding-box;
    transition: background-color 160ms ease;
}
scrollbar slider:hover {
    background-color: @vl_fg3;
}
tooltip.background {
    background-color: @vl_tooltip;
    color: #f1f1ef;
    border-radius: 10px;
    border: 1px solid rgba(255, 255, 255, 0.10);
    box-shadow: 0 8px 24px -8px rgba(0, 0, 0, 0.5);
}
tooltip.background label {
    padding: 2px 6px;
    font-size: 12px;
}

/* ---- Progress bar ------------------------------------------------------ */
progressbar.voltless-progress > trough {
    min-height: 3px;
    border: none;
    border-radius: 2px;
    background-color: @vl_track;
    background-image: none;
    box-shadow: none;
}
progressbar.voltless-progress > trough > progress {
    min-height: 3px;
    border: none;
    border-radius: 2px;
    background-color: @vl_accent;
    background-image: linear-gradient(90deg, @vl_accent, @vl_accent2);
    box-shadow: 0 0 10px 0 @vl_glow;
    transition: min-width 160ms ease;
}
progressbar.voltless-progress.ok > trough > progress {
    background-image: none;
    background-color: @vl_ok;
    box-shadow: 0 0 12px 0 @vl_ok_tint;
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
    // `--background` (or `--hidden`/`--daemon`): the backend only, with no GTK
    // at all (see daemon.rs). This is what autostart runs, and what the window
    // hands over to when it is closed.
    let background =
        std::env::args().any(|a| a == "--background" || a == "--hidden" || a == "--daemon");
    if background {
        return if daemon::run() == 0 {
            glib::ExitCode::SUCCESS
        } else {
            glib::ExitCode::FAILURE
        };
    }

    // Window mode. If the background daemon is running it owns the phone link:
    // ask it to leave (and wait for it) before taking over. If another window
    // is already open, GApplication below just raises that one.
    if instance::claim(instance::Role::Gui) == instance::Claim::Free {
        instance::serve(instance::Role::Gui);
    }

    let app = Application::builder()
        .application_id("dev.local.airdrop-lan")
        .build();

    // Ctrl+Q quits for good (no background daemon afterwards). Closing the
    // window instead hands the phone link to the light daemon.
    let quit = gio::SimpleAction::new("quit", None);
    {
        let app = app.clone();
        quit.connect_activate(move |_, _| {
            instance::cleanup();
            app.quit();
        });
    }
    app.add_action(&quit);
    app.set_accels_for_action("app.quit", &["<Primary>q"]);

    app.connect_activate(move |app| {
        if let Some(win) = MAIN_WINDOW.with(|w| w.borrow().clone()) {
            win.present();
            return;
        }
        load_css();
        install_icon();
        let win = build_ui(app, true);
        MAIN_WINDOW.with(|w| *w.borrow_mut() = Some(win));
    });
    // Our own flags are handled above; GApplication must not see them.
    app.run_with_args(&["airdrop-lan"])
}

/// User-selectable appearance. `System` follows the desktop light/dark setting.
#[derive(Clone, Copy, PartialEq, Eq)]
enum Appearance {
    System,
    Light,
    Dark,
}

impl Appearance {
    fn as_str(self) -> &'static str {
        match self {
            Appearance::System => "system",
            Appearance::Light => "light",
            Appearance::Dark => "dark",
        }
    }

    fn from_str(s: &str) -> Self {
        match s.trim() {
            "light" => Appearance::Light,
            "dark" => Appearance::Dark,
            _ => Appearance::System,
        }
    }
}

thread_local! {
    /// Currently selected appearance mode.
    static MODE: Cell<Appearance> = const { Cell::new(Appearance::System) };
    /// What the desktop itself asked for, captured before we ever override it.
    static SYSTEM_DARK: Cell<bool> = const { Cell::new(false) };
    /// The application stylesheet, kept so it can be reloaded on a mode change.
    static PROVIDER: RefCell<Option<CssProvider>> = const { RefCell::new(None) };
    /// The one main window, kept alive (hidden) after "close".
    static MAIN_WINDOW: RefCell<Option<ApplicationWindow>> = const { RefCell::new(None) };
}

/// Replaces this process with the background daemon. Returns only on failure.
fn hand_over_to_daemon() {
    let err = instance::exec_daemon();
    eprintln!("airdrop-lan: could not start the background daemon: {err}");
}

/// Where the chosen appearance is remembered (separate from settings.json so
/// the rest of the app's settings handling is untouched).
fn appearance_path() -> PathBuf {
    identity::config_dir().join("appearance")
}

fn load_appearance() -> Appearance {
    std::fs::read_to_string(appearance_path())
        .map(|s| Appearance::from_str(&s))
        .unwrap_or(Appearance::System)
}

fn save_appearance(mode: Appearance) {
    let _ = std::fs::create_dir_all(identity::config_dir());
    let _ = std::fs::write(appearance_path(), mode.as_str());
}

fn current_appearance() -> Appearance {
    MODE.with(|m| m.get())
}

/// True when GTK's settings currently describe a dark desktop.
fn settings_say_dark() -> bool {
    gtk::Settings::default()
        .map(|s| {
            s.is_gtk_application_prefer_dark_theme()
                || s.gtk_theme_name()
                    .map(|n| n.to_lowercase().contains("dark"))
                    .unwrap_or(false)
        })
        .unwrap_or(false)
}

/// Whether the dark palette should be used right now.
fn use_dark_palette() -> bool {
    match current_appearance() {
        Appearance::Light => false,
        Appearance::Dark => true,
        Appearance::System => SYSTEM_DARK.with(|d| d.get()),
    }
}

/// Builds the full stylesheet (palette + rules) for the current appearance.
fn build_css() -> String {
    let palette = if use_dark_palette() {
        PALETTE_DARK
    } else {
        PALETTE_LIGHT
    };
    format!("{palette}\n{STYLE_CSS}")
}

fn reload_css() {
    PROVIDER.with(|p| {
        if let Some(provider) = p.borrow().as_ref() {
            provider.load_from_data(&build_css());
        }
    });
}

/// Switches the appearance live (and keeps GTK's own widgets, such as the
/// window buttons and scrollbars, in step with it).
fn apply_appearance(mode: Appearance) {
    MODE.with(|m| m.set(mode));
    if let Some(settings) = gtk::Settings::default() {
        settings.set_gtk_application_prefer_dark_theme(use_dark_palette());
    }
    reload_css();
}

/// Installs the application stylesheet for the default display and keeps it
/// in sync with the chosen appearance and the system light/dark setting.
fn load_css() {
    SYSTEM_DARK.with(|d| d.set(settings_say_dark()));
    MODE.with(|m| m.set(load_appearance()));

    let provider = CssProvider::new();
    provider.load_from_data(&build_css());
    if let Some(display) = gdk::Display::default() {
        gtk::style_context_add_provider_for_display(
            &display,
            &provider,
            gtk::STYLE_PROVIDER_PRIORITY_APPLICATION,
        );
    }
    PROVIDER.with(|p| *p.borrow_mut() = Some(provider));

    if let Some(settings) = gtk::Settings::default() {
        // Make GTK's own widgets match a forced Light/Dark choice at startup.
        if current_appearance() != Appearance::System {
            settings.set_gtk_application_prefer_dark_theme(use_dark_palette());
        }
        // Only follow desktop changes while in System mode.
        settings.connect_gtk_application_prefer_dark_theme_notify(|_| {
            if current_appearance() == Appearance::System {
                SYSTEM_DARK.with(|d| d.set(settings_say_dark()));
                reload_css();
            }
        });
        settings.connect_gtk_theme_name_notify(|_| {
            if current_appearance() == Appearance::System {
                SYSTEM_DARK.with(|d| d.set(settings_say_dark()));
                reload_css();
            }
        });
    }
}

/// A pill-shaped button. `variant` is one of "", "accent", "danger",
/// "subtle". Returns the button and its text label so callers can retitle it.
fn fluent_button(icon_name: Option<&str>, text: &str, variant: &str) -> (Button, Label) {
    let row = GtkBox::new(Orientation::Horizontal, 8);
    row.set_halign(gtk::Align::Center);
    if let Some(name) = icon_name {
        let icon = Image::from_icon_name(name);
        icon.set_pixel_size(16);
        row.append(&icon);
    }
    let label = Label::new(Some(text));
    row.append(&label);

    let button = Button::new();
    button.set_child(Some(&row));
    button.add_css_class("voltless-btn");
    if !variant.is_empty() {
        button.add_css_class(variant);
    }
    (button, label)
}

/// A round tinted badge holding a symbolic icon.
fn icon_badge(icon_name: &str, icon_px: i32, large: bool) -> (GtkBox, Image) {
    let badge = GtkBox::new(Orientation::Horizontal, 0);
    badge.add_css_class("voltless-badge");
    if large {
        badge.add_css_class("large");
    }
    badge.set_halign(gtk::Align::Center);
    badge.set_valign(gtk::Align::Center);
    // Explicitly non-expanding so a hexpand child inside can't stretch the
    // circle when the badge sits in a wider row.
    badge.set_hexpand(false);
    badge.set_vexpand(false);
    let icon = Image::from_icon_name(icon_name);
    icon.set_pixel_size(icon_px);
    icon.set_hexpand(true);
    icon.set_halign(gtk::Align::Center);
    icon.set_valign(gtk::Align::Center);
    badge.append(&icon);
    (badge, icon)
}

/// Coarse classification of a device-status string, used purely for visual
/// feedback (icon + badge color). The controller never sends this itself.
#[derive(Clone, Copy, PartialEq)]
enum StatusKind {
    Warn,
    Ok,
    Busy,
}

fn status_kind(status: &str) -> StatusKind {
    let lower = status.to_lowercase();
    if lower.contains("fail") || lower.contains("error") || lower.contains("no paired") {
        StatusKind::Warn
    } else if lower.contains("paired") || lower.contains("connected") {
        StatusKind::Ok
    } else {
        StatusKind::Busy
    }
}

/// Picks a symbolic icon name for a device-status string coming from the
/// controller. This is purely cosmetic UI feedback; the controller never
/// sends icon names itself.
fn status_icon_name(status: &str) -> &'static str {
    match status_kind(status) {
        StatusKind::Warn => "dialog-warning-symbolic",
        StatusKind::Ok => "bluetooth-active-symbolic",
        StatusKind::Busy => "content-loading-symbolic",
    }
}

fn apply_status_badge(badge: &GtkBox, icon: &Image, status: &str) {
    for class in ["ok", "warn", "busy"] {
        badge.remove_css_class(class);
    }
    badge.add_css_class(match status_kind(status) {
        StatusKind::Warn => "warn",
        StatusKind::Ok => "ok",
        StatusKind::Busy => "busy",
    });
    icon.set_icon_name(Some(status_icon_name(status)));
}

fn build_ui(app: &Application, show: bool) -> ApplicationWindow {
    let (cmd_tx, cmd_rx) = mpsc::unbounded_channel::<AppCommand>();
    let (ui_tx, mut ui_rx) = mpsc::unbounded_channel::<UiEvent>();

    // The async backend (Bluetooth/Wi-Fi/transfer) runs on its own thread
    // with its own Tokio runtime, so it never blocks GTK's single-threaded
    // main loop. All cross-thread traffic goes through the two mpsc channels
    // above.
    std::thread::spawn(move || {
        // Two workers (not one per CPU core) and short-lived helper threads: the
        // backend is mostly idle I/O, and every extra thread costs memory.
        let rt = tokio::runtime::Builder::new_multi_thread()
            .worker_threads(2)
            .max_blocking_threads(8)
            .thread_keep_alive(std::time::Duration::from_secs(2))
            .enable_all()
            .build()
            .expect("failed to start Tokio runtime");
        rt.block_on(controller::run_controller(cmd_rx, ui_tx));
    });

    let window = ApplicationWindow::builder()
        .application(app)
        .title("Voltless")
        .default_width(460)
        .default_height(740)
        .build();
    window.set_size_request(380, -1);
    window.add_css_class("voltless-window");

    // --- Title bar: centered wordmark, settings on the right.
    let header = HeaderBar::new();
    header.add_css_class("voltless-titlebar");

    let app_mark = Image::from_icon_name(ICON_NAME);
    app_mark.set_pixel_size(18);
    app_mark.set_margin_end(10);
    let title_label = Label::new(Some("VOLTLESS"));
    title_label.add_css_class("voltless-app-title");
    let brand = GtkBox::new(Orientation::Horizontal, 0);
    brand.set_valign(gtk::Align::Center);
    brand.append(&app_mark);
    brand.append(&title_label);
    header.set_title_widget(Some(&brand));

    let settings_btn = Button::from_icon_name("emblem-system-symbolic");
    settings_btn.add_css_class("voltless-icon-btn");
    settings_btn.set_tooltip_text(Some("Settings"));
    settings_btn.set_valign(gtk::Align::Center);
    header.pack_end(&settings_btn);
    window.set_titlebar(Some(&header));

    // --- Root layout.
    let root = GtkBox::new(Orientation::Vertical, 14);
    root.set_margin_top(4);
    root.set_margin_bottom(24);
    root.set_margin_start(24);
    root.set_margin_end(24);

    // --- File drop zone card: pick a file by button click or drag-and-drop.
    let dropzone = GtkBox::new(Orientation::Vertical, 0);
    dropzone.add_css_class("voltless-dropzone");
    dropzone.set_vexpand(true);

    let drop_inner = GtkBox::new(Orientation::Vertical, 6);
    drop_inner.set_halign(gtk::Align::Center);
    drop_inner.set_valign(gtk::Align::Center);
    drop_inner.set_vexpand(true);

    let (drop_badge, drop_icon) = icon_badge("document-send-symbolic", 28, true);
    drop_badge.set_margin_bottom(14);

    let file_label = Label::new(Some("Drag and drop a file here"));
    file_label.add_css_class("voltless-title");
    file_label.set_justify(gtk::Justification::Center);
    file_label.set_ellipsize(gtk::pango::EllipsizeMode::Middle);
    file_label.set_max_width_chars(34);

    let file_meta = Label::new(Some("or browse your computer to choose one"));
    file_meta.add_css_class("voltless-secondary");
    file_meta.set_justify(gtk::Justification::Center);

    let (pick_btn, pick_text) = fluent_button(Some("document-open-symbolic"), "Browse files", "");
    pick_btn.set_halign(gtk::Align::Center);
    pick_btn.set_margin_top(14);

    drop_inner.append(&drop_badge);
    drop_inner.append(&file_label);
    drop_inner.append(&file_meta);
    drop_inner.append(&pick_btn);
    dropzone.append(&drop_inner);
    root.append(&dropzone);

    // --- Device status card.
    let device_card = GtkBox::new(Orientation::Horizontal, 16);
    device_card.add_css_class("voltless-card");
    let (device_badge, device_icon) = icon_badge("content-loading-symbolic", 18, false);
    device_badge.add_css_class("busy");
    let device_text = GtkBox::new(Orientation::Vertical, 2);
    device_text.set_valign(gtk::Align::Center);
    device_text.set_hexpand(true);
    let device_caption = Label::new(Some("PAIRED DEVICE"));
    device_caption.set_xalign(0.0);
    device_caption.add_css_class("voltless-micro");
    let device_label = Label::new(Some("Checking paired device..."));
    device_label.set_xalign(0.0);
    device_label.set_wrap(true);
    device_label.add_css_class("voltless-strong");
    device_text.append(&device_caption);
    device_text.append(&device_label);
    device_card.append(&device_badge);
    device_card.append(&device_text);
    root.append(&device_card);

    // --- Transfer card: progress + status.
    let transfer_card = GtkBox::new(Orientation::Vertical, 12);
    transfer_card.add_css_class("voltless-card");

    let transfer_head = GtkBox::new(Orientation::Horizontal, 8);
    let transfer_title = Label::new(Some("TRANSFER"));
    transfer_title.set_xalign(0.0);
    transfer_title.set_hexpand(true);
    transfer_title.add_css_class("voltless-micro");
    let percent_label = Label::new(Some("0%"));
    percent_label.set_xalign(1.0);
    percent_label.add_css_class("voltless-percent");
    transfer_head.append(&transfer_title);
    transfer_head.append(&percent_label);

    let progress = ProgressBar::new();
    progress.add_css_class("voltless-progress");
    progress.set_hexpand(true);
    progress.set_valign(gtk::Align::Center);

    let status_row = GtkBox::new(Orientation::Horizontal, 8);
    let status_icon = Image::new();
    status_icon.set_pixel_size(16);
    status_icon.set_valign(gtk::Align::Center);
    status_icon.set_visible(false);
    let status_label = Label::new(Some("No transfer in progress"));
    status_label.set_wrap(true);
    status_label.set_xalign(0.0);
    status_label.set_hexpand(true);
    status_label.add_css_class("voltless-status");
    status_row.append(&status_icon);
    status_row.append(&status_label);

    transfer_card.append(&transfer_head);
    transfer_card.append(&progress);
    transfer_card.append(&status_row);
    root.append(&transfer_card);

    // --- Clipboard sync card (Bluetooth-only; see clipboard.rs / clipsync.rs).
    clipsync::install(&root);

    // --- Primary actions.
    let btn_row = GtkBox::new(Orientation::Horizontal, 10);
    btn_row.set_homogeneous(true);
    btn_row.set_margin_top(6);

    let (send_btn, _send_text) = fluent_button(Some("document-send-symbolic"), "Send", "accent");
    send_btn.set_sensitive(false);

    let (cancel_btn, _cancel_text) = fluent_button(Some("process-stop-symbolic"), "Cancel", "");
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
        let file_meta = file_meta.clone();
        let pick_text = pick_text.clone();
        let drop_icon = drop_icon.clone();
        let dropzone = dropzone.clone();
        let send_btn = send_btn.clone();
        move |path: PathBuf| {
            let size = std::fs::metadata(&path).map(|m| m.len()).unwrap_or(0);
            let name = path
                .file_name()
                .map(|n| n.to_string_lossy().to_string())
                .unwrap_or_default();
            file_label.set_text(&name);
            file_label.set_tooltip_text(Some(&path.to_string_lossy()));
            file_meta.set_text(&format!("{} · Ready to send", human_size(size)));
            pick_text.set_text("Choose a different file");
            drop_icon.set_icon_name(Some("text-x-generic-symbolic"));
            dropzone.add_css_class("has-file");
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
    let status_icon_c = status_icon.clone();
    let device_badge_c = device_badge.clone();
    let device_icon_c = device_icon.clone();
    let device_c = device_label.clone();
    let send_btn_c = send_btn.clone();
    let cancel_btn_c = cancel_btn.clone();
    glib::spawn_future_local(async move {
        while let Some(event) = ui_rx.recv().await {
            match event {
                UiEvent::DeviceStatus(s) => {
                    apply_status_badge(&device_badge_c, &device_icon_c, &s);
                    device_c.set_text(&s);
                }
                UiEvent::Progress(p) => {
                    progress_c.remove_css_class("ok");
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
                    status_icon_c.set_visible(false);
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
                    status_icon_c.remove_css_class("voltless-status-ok");
                    status_icon_c.remove_css_class("voltless-status-error");
                    status_icon_c.add_css_class(if ok {
                        "voltless-status-ok"
                    } else {
                        "voltless-status-error"
                    });
                    status_icon_c.set_icon_name(Some(if ok {
                        "emblem-ok-symbolic"
                    } else {
                        "dialog-error-symbolic"
                    }));
                    status_icon_c.set_visible(true);
                    status_c.set_text(&message);
                    if ok {
                        progress_c.add_css_class("ok");
                    } else {
                        progress_c.remove_css_class("ok");
                    }
                    progress_c.set_fraction(if ok { 1.0 } else { 0.0 });
                    percent_c.set_text(if ok { "100%" } else { "0%" });
                    send_btn_c.set_sensitive(true);
                    cancel_btn_c.set_sensitive(false);
                }
            }
        }
    });

    // Closing the window must not stop transfers or clipboard sync, but this
    // process carries GTK (~150 MB). Hand over to the light background daemon
    // instead: the same program re-executed without a GUI. If a transfer is
    // running right now, hide the window and hand over once it finishes.
    window.connect_close_request(|w| {
        if bluetooth::TRANSFER_ACTIVE.load(std::sync::atomic::Ordering::Relaxed) {
            w.set_visible(false);
            let window = w.clone();
            glib::timeout_add_seconds_local(2, move || {
                // Reopened in the meantime: stay as the window.
                if window.is_visible() {
                    return glib::ControlFlow::Break;
                }
                if bluetooth::TRANSFER_ACTIVE.load(std::sync::atomic::Ordering::Relaxed) {
                    return glib::ControlFlow::Continue;
                }
                hand_over_to_daemon();
                glib::ControlFlow::Break
            });
            return glib::Propagation::Stop;
        }
        hand_over_to_daemon();
        // Only reached if the hand-over failed: keep running, hidden.
        w.set_visible(false);
        glib::Propagation::Stop
    });
    if show {
        window.present();
    }
    window
}

// --- Settings-window building blocks (Windows 11 "Settings"-style groups) ---

/// Small bold heading shown above a group of settings.
fn settings_section(text: &str) -> Label {
    let label = Label::new(Some(&text.to_uppercase()));
    label.set_xalign(0.0);
    label.add_css_class("voltless-section");
    label
}

/// A rounded card that stacks `settings_row`s separated by hairlines.
fn settings_group() -> GtkBox {
    let group = GtkBox::new(Orientation::Vertical, 0);
    group.add_css_class("voltless-group");
    group
}

/// One row inside a group (vertical so callers can stack content).
fn settings_row() -> GtkBox {
    let row = GtkBox::new(Orientation::Vertical, 10);
    row.add_css_class("voltless-row");
    row
}

/// A title with an optional wrapped description underneath.
fn text_block(title: &str, description: Option<&str>) -> GtkBox {
    let block = GtkBox::new(Orientation::Vertical, 2);
    block.set_hexpand(true);
    block.set_valign(gtk::Align::Center);
    let title_label = Label::new(Some(title));
    title_label.set_xalign(0.0);
    title_label.set_wrap(true);
    title_label.add_css_class("voltless-strong");
    block.append(&title_label);
    if let Some(description) = description {
        let desc = Label::new(Some(description));
        desc.set_xalign(0.0);
        desc.set_wrap(true);
        desc.add_css_class("voltless-caption");
        block.append(&desc);
    }
    block
}

/// A row with text on the left and a single control on the right.
fn action_row(title: &str, description: &str, control: &Button) -> GtkBox {
    let row = settings_row();
    let line = GtkBox::new(Orientation::Horizontal, 16);
    line.append(&text_block(title, Some(description)));
    control.set_valign(gtk::Align::Center);
    line.append(control);
    row.append(&line);
    row
}

fn open_settings_dialog(parent: &ApplicationWindow, cmd_tx: mpsc::UnboundedSender<AppCommand>) {
    // GtkDialog was deprecated in GTK 4.10; use a modal GtkWindow instead.
    let settings_window = GtkWindow::builder()
        .title("Settings")
        .transient_for(parent)
        .modal(true)
        .default_width(460)
        .default_height(820)
        .build();
    settings_window.add_css_class("voltless-window");

    let header = HeaderBar::new();
    header.add_css_class("voltless-titlebar");
    header.set_show_title_buttons(true);
    let header_title = Label::new(Some("SETTINGS"));
    header_title.add_css_class("voltless-app-title");
    header_title.set_valign(gtk::Align::Center);
    header.set_title_widget(Some(&header_title));
    settings_window.set_titlebar(Some(&header));

    let box_ = GtkBox::new(Orientation::Vertical, 8);
    box_.set_margin_top(4);
    box_.set_margin_bottom(20);
    box_.set_margin_start(24);
    box_.set_margin_end(24);

    let info_label = Label::new(Some("Paired device status is shown on the main window."));
    info_label.set_wrap(true);
    info_label.set_xalign(0.0);
    info_label.set_margin_start(4);
    info_label.add_css_class("voltless-secondary");
    box_.append(&info_label);

    let cfg = settings::load();

    // --- Appearance: System / Light / Dark.
    box_.append(&settings_section("Appearance"));
    let appearance_group = settings_group();
    let appearance_row = settings_row();
    appearance_row.append(&text_block(
        "Theme",
        Some("Match your system, or always use light or dark."),
    ));
    let segmented = GtkBox::new(Orientation::Horizontal, 2);
    segmented.add_css_class("voltless-segmented");
    segmented.set_homogeneous(true);
    let seg_system = gtk::ToggleButton::with_label("System");
    let seg_light = gtk::ToggleButton::with_label("Light");
    let seg_dark = gtk::ToggleButton::with_label("Dark");
    seg_light.set_group(Some(&seg_system));
    seg_dark.set_group(Some(&seg_system));
    match current_appearance() {
        Appearance::System => seg_system.set_active(true),
        Appearance::Light => seg_light.set_active(true),
        Appearance::Dark => seg_dark.set_active(true),
    }
    for (button, mode) in [
        (&seg_system, Appearance::System),
        (&seg_light, Appearance::Light),
        (&seg_dark, Appearance::Dark),
    ] {
        button.set_hexpand(true);
        segmented.append(button);
        button.connect_toggled(move |b| {
            if b.is_active() {
                apply_appearance(mode);
                save_appearance(mode);
            }
        });
    }
    appearance_row.append(&segmented);
    appearance_group.append(&appearance_row);
    box_.append(&appearance_group);

    // --- Phone Bluetooth address (manual override for discovery).
    box_.append(&settings_section("Phone"));
    let phone_group = settings_group();
    let mac_row = settings_row();
    mac_row.append(&text_block(
        "Phone Bluetooth address",
        Some("Use this if the phone isn't found automatically. Find it in Android: Settings > About phone > Bluetooth address."),
    ));
    let mac_line = GtkBox::new(Orientation::Horizontal, 8);
    let mac_entry = gtk::Entry::new();
    mac_entry.add_css_class("voltless-entry");
    mac_entry.set_hexpand(true);
    mac_entry.set_placeholder_text(Some("AA:BB:CC:DD:EE:FF"));
    if let Some(mac) = &cfg.bt_mac {
        mac_entry.set_text(mac);
    }
    let (mac_save, _mac_save_text) = fluent_button(None, "Save", "accent");
    mac_line.append(&mac_entry);
    mac_line.append(&mac_save);
    mac_row.append(&mac_line);
    phone_group.append(&mac_row);
    box_.append(&phone_group);

    // --- Where received files are saved.
    box_.append(&settings_section("Received files"));
    let storage_group = settings_group();
    let dir_row_box = settings_row();
    dir_row_box.append(&text_block("Save received files to", None));
    let dir_label = Label::new(Some(&settings::save_dir().to_string_lossy()));
    dir_label.set_xalign(0.0);
    dir_label.set_wrap(true);
    dir_label.set_selectable(true);
    dir_label.add_css_class("voltless-caption");
    dir_row_box.append(&dir_label);
    let dir_row = GtkBox::new(Orientation::Horizontal, 8);
    let (dir_choose, _dir_choose_text) =
        fluent_button(Some("folder-open-symbolic"), "Choose folder…", "");
    let (dir_reset, _dir_reset_text) = fluent_button(None, "Reset to Downloads", "subtle");
    dir_row.append(&dir_choose);
    dir_row.append(&dir_reset);
    dir_row_box.append(&dir_row);
    storage_group.append(&dir_row_box);
    box_.append(&storage_group);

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

    // --- Connection management.
    let (reconnect_btn, _reconnect_text) =
        fluent_button(Some("view-refresh-symbolic"), "Reconnect", "");
    let (radios_btn, _radios_text) = fluent_button(None, "Turn on", "");
    let (forget_btn, _forget_text) =
        fluent_button(Some("edit-delete-symbolic"), "Forget Device", "danger");

    box_.append(&settings_section("Connection"));
    let conn_group = settings_group();
    conn_group.append(&action_row(
        "Reconnect",
        "Re-establish the Bluetooth link with your phone.",
        &reconnect_btn,
    ));
    conn_group.append(&action_row(
        "Turn on Wi-Fi & Bluetooth",
        "Enable the radios needed for transfers.",
        &radios_btn,
    ));
    box_.append(&conn_group);

    box_.append(&settings_section("Danger zone"));
    let danger_group = settings_group();
    danger_group.append(&action_row(
        "Forget this device",
        "Remove the pairing. You will need to pair the phone again.",
        &forget_btn,
    ));
    box_.append(&danger_group);

    let scroller = ScrolledWindow::new();
    scroller.set_hscrollbar_policy(gtk::PolicyType::Never);
    scroller.set_child(Some(&box_));
    settings_window.set_child(Some(&scroller));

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
