<div align="center">

<img src="assets/voltless.png" width="96" height="96" alt="Voltless icon">

<h1>Voltless</h1>

<p><strong>Send files between your Android phone and Linux laptop at full Wi-Fi speed, with Bluetooth doing the waking up.</strong></p>

<p>
A native GTK4 desktop app and an Android companion that agree on a transfer over low-power Bluetooth,<br>
bring up a temporary Wi-Fi link only when needed, move the file encrypted, and tear everything down again.
</p>

<p>
<img alt="Desktop" src="https://img.shields.io/badge/desktop-Linux%20x86--64-1f2328?style=flat-square">
<img alt="Mobile" src="https://img.shields.io/badge/mobile-Android%2010%2B-1f2328?style=flat-square">
<img alt="Built with Rust" src="https://img.shields.io/badge/desktop-Rust%20%2B%20GTK4-1f2328?style=flat-square">
<img alt="Built with Kotlin" src="https://img.shields.io/badge/mobile-Kotlin%20%2B%20Compose-1f2328?style=flat-square">
<img alt="Encryption" src="https://img.shields.io/badge/transfer-ChaCha20--Poly1305-1f2328?style=flat-square">
<img alt="Status" src="https://img.shields.io/badge/status-early%20development-b54708?style=flat-square">
</p>

<p>
<a href="#how-it-works">How it works</a> &nbsp;·&nbsp;
<a href="#features">Features</a> &nbsp;·&nbsp;
<a href="#getting-started">Getting started</a> &nbsp;·&nbsp;
<a href="#building">Building</a> &nbsp;·&nbsp;
<a href="#troubleshooting">Troubleshooting</a> &nbsp;·&nbsp;
<a href="#protocol">Protocol</a>
</p>

</div>

---

## Overview

Voltless exists because of one trade-off: **Bluetooth is cheap on battery, Wi-Fi is fast.**
Keeping a Wi-Fi hotspot or a scanning radio running all day just in case you send a file is
wasteful, and Bluetooth alone is far too slow for anything large.

So Voltless uses each for what it is good at:

- **Bluetooth (RFCOMM)** is the always-available, low-power *control channel*. It carries a few
  hundred bytes of JSON: "I have a file", "yes, send it", "here is how to reach me".
- **Wi-Fi** is the *data channel*, brought up only for the duration of a transfer and shut down
  afterwards. If both devices are already on the same network, Bluetooth is skipped entirely.

<table>
<tr>
<td width="33%" valign="top">

**Wi-Fi first, Bluetooth to wake**<br>
Already on the same network? The devices find each other over mDNS and Bluetooth is never
touched. Otherwise Bluetooth is the way to get a fast link started.

</td>
<td width="33%" valign="top">

**The phone is the hotspot**<br>
Android always provides the access point and the laptop always joins as a client, so the
laptop never needs to start or reconfigure an access point.

</td>
<td width="33%" valign="top">

**Encrypted end to end**<br>
Each transfer uses a fresh random 32-byte key that travels only over the bonded Bluetooth
link. File bytes are ChaCha20-Poly1305 frames, verified by SHA-256 at the end.

</td>
</tr>
</table>

---

## How it works

```
        ┌─────────────┐   1. control channel (Wi-Fi if shared, else Bluetooth RFCOMM)   ┌─────────────┐
        │   Android   │ ◄──────────────────────────────────────────────────────────► │    Linux    │
        │             │   2. "hotspot starting"  ─────────────────────────────────────► │             │
        │  hotspot ON │                                       laptop starts scanning     │  nmcli scan │
        │             │   3. SSID + password  ─────────────────────────────────────────► │  joins by   │
        │             │                                                                  │  SSID       │
        │             │   4. encrypted TCP stream (port 51117) ◄══════════════════════► │             │
        └─────────────┘   5. SHA-256 ack, hotspot off, laptop's old Wi-Fi restored       └─────────────┘
```

### Reaching the other device

Both sides try the same ladder, cheapest and fastest first, and stop at the first rung that
answers as a verified Voltless peer:

| # | Method | Notes |
|---|---|---|
| 1 | **Last known Wi-Fi endpoint** | Short timeout; skipped when the device has no network |
| 2 | **mDNS discovery** (`_voltless-ctrl._tcp`) | Finds the peer by its persistent device ID, never by IP |
| 3 | **Bluetooth, SDP-advertised channel** | Asks the phone's SDP server which RFCOMM channel Voltless is on |
| 4 | **Bluetooth, BlueZ profile connect** | Uses BlueZ's cached service record |
| 5 | **Bluetooth, channel probe (1–30)** | Last resort; channels speaking another protocol are dropped after two non-JSON lines |

Every channel, whatever the transport, starts with the same `Hello` / `HelloAck` exchange so
identity is verified the same way everywhere. On Bluetooth, both ends say `Hello` immediately
(neither side has to guess who dialled), and a bonded device that comes back with a new ID
— for example after reinstalling the app — is adopted rather than refused.

### Sending from Android → laptop

1. You pick a file. **Three things start at once:** the SHA-256 checksum, the control link, and
   — when the phone is not on Wi-Fi, or the link had to come over Bluetooth — the **hotspot**.
2. The moment the link is up the phone sends `HotspotStarting`, so the laptop begins scanning
   for the SSID *while the phone is still finishing*.
3. The phone sends the request with the SSID and password. The laptop joins the hotspot by
   SSID (a hidden profile, so it doesn't wait for a scan result), opens its listener and
   replies `ReceiveReady`.
4. The phone dials the laptop and uploads. The laptop verifies the SHA-256, acks, and restores
   whatever Wi-Fi connection it had before. The phone switches off the hotspot only if it was
   the one that started it.

### Sending from laptop → Android

1. The laptop hashes the file and sends an offer. The phone asks you to accept (or auto-accepts).
2. If the devices share a network, the laptop connects straight away. Otherwise the phone starts
   its hotspot — in parallel with its reply when auto-accept is on — and the laptop joins it.
3. The laptop streams the file; the phone verifies and acks.

---

## Features

### Transfer

- Share from any Android app (**Share → Voltless**) or use **Send file** in the app.
- Drag a file onto the laptop window, or pick one with the file chooser.
- Streaming transfer: files are never loaded into memory.
- Cancel from either side; a failure on one side is reported with its reason on the other.
- Received files go to `~/Downloads` on Linux (configurable) and `Downloads/Voltless` on
  Android (or a folder you choose). Name collisions get a numeric suffix; nothing is overwritten.

### Clipboard sync

- Copy on one device, paste on the other. It runs over its **own Bluetooth RFCOMM link** (never
  Wi-Fi or the hotspot), separate from the file-transfer control channel, so it works without any
  network and a large image can never delay a file transfer.
- **Text** up to 200 KB and **images** up to 3 MB (PNG as-is; anything larger is re-encoded as
  JPEG). A single small UTF-8 text file copied in the file manager is sent as text. Video and
  other files are not synced.
- The laptop has an **Auto-sync** switch and a **Send clipboard now** button on the main window.
  Password-manager entries (`x-kde-passwordManagerHint`) are never sent automatically.
- Android only lets an app read the clipboard while it is on screen. The phone therefore sends
  automatically while Voltless is open, and otherwise through the notification's **Send
  clipboard** button, **Share → Voltless** on selected text, or the in-app button. What the
  laptop copies reaches the phone in the background.
- Only the registered phone is served, and every clip is size-limited and SHA-256 verified.

### Connectivity

- Persistent device identity: devices are recognised by a random UUID, never by MAC, SSID or IP,
  so MAC randomisation, new DHCP leases and hotspot renames don't break pairing.
- Wi-Fi first with automatic Bluetooth fallback, and the reverse wake-up path described above.
- Radios on demand: the laptop turns Wi-Fi and Bluetooth on (including clearing `rfkill` soft
  blocks) when it needs them, with a **Turn on Wi-Fi & Bluetooth** button in Settings. The phone
  turns Bluetooth on if it can; it never switches Wi-Fi on, because it is the hotspot side.
- Patient hotspot join: background `nmcli` rescans start the instant the phone signals, the
  laptop joins by SSID, falls back to a scan-based join, and tries the phone's endpoint before
  ever reporting an `nmcli` failure.

### Security

- Transfers are authenticated and encrypted with ChaCha20-Poly1305; each direction uses its own
  nonce space, and a connection is only accepted once its first frame authenticates.
- Bluetooth sockets are secure (bonded and encrypted).
- The laptop stores the registered device in the system keyring (Secret Service); the optional
  manual hotspot password on Android is sealed with an Android Keystore key.
- Filenames are reduced to a bare name, hashes and session IDs are validated, and the Wi-Fi
  profile Voltless created is deleted again afterwards. Profiles you already had are never touched.

### Designed to be light

| Principle | What it means |
|---|---|
| **Bluetooth for idle** | The always-on part is a Bluetooth listener, not a Wi-Fi radio |
| **Hotspot only while sending** | Started for the transfer, stopped afterwards (only if Voltless started it) |
| **Work in parallel** | Checksum, link set-up and hotspot start overlap instead of queueing |
| **Skip what can't work** | No Wi-Fi look-up when the laptop has no network; no hotspot when a shared LAN exists |
| **Bounded scanning** | Rescan bursts stop as soon as the join succeeds, fails or is cancelled |

---

## Getting started

### Requirements

**Linux**

| | |
|---|---|
| **Architecture** | x86-64 |
| **Toolkit** | GTK 4.10 or newer |
| **Bluetooth** | BlueZ and a Bluetooth adapter |
| **Network** | NetworkManager (`nmcli`) |
| **Keyring** | A Secret Service provider (GNOME Keyring, KWallet, …) |
| **Optional** | `rfkill`, used to clear soft-blocked radios |

**Android**

| | |
|---|---|
| **Version** | Android 10 (API 29) or newer |
| **Hotspot control** | [Shizuku](https://shizuku.rikka.app/) running and authorised for Voltless — starting a hotspot normally requires a privileged API |
| **No Shizuku?** | Settings → Hotspot → *local-only hotspot* works as a fallback on many devices |

### First run

1. **Pair** the phone and the laptop in your normal Bluetooth settings.
2. **Start Voltless on the laptop.** It registers its Bluetooth profile and advertises itself on
   the local network.
3. **Open Voltless on the phone**, grant the permissions it asks for, and start Shizuku.
   In *Settings → Hotspot* choose *Grant* for Shizuku.
4. **Send a file** from either side. The first successful handshake registers the other device
   automatically; there is nothing to configure.

If the phone isn't found automatically, enter its Bluetooth address in the laptop's *Settings*
(Android: *Settings → About phone → Bluetooth address*), or choose the laptop in the phone's
*Settings → Laptop*.

---

## Install on Linux

Voltless can be built directly from Git and installed for the current user. The installer
renames the compiled executable to `voltless`, installs the application icon from `assets/`,
and creates a desktop entry named `voltless.desktop`. No `sudo` is used for the user-level
installation.

### One-command installation from Git

**Requirements:** Git, Rust/Cargo (stable), GTK 4 development files, GLib, D-Bus development
files, a C compiler and `pkg-config`.

On Arch Linux:

```bash
sudo pacman -S --needed git rust gtk4 glib2 dbus pkgconf base-devel
```

On Debian / Ubuntu:

```bash
sudo apt install git build-essential pkg-config libgtk-4-dev libglib2.0-dev libdbus-1-dev
```

Then run:

```bash
set -euo pipefail

REPO="https://github.com/shlok2721-web/Voltless.git"
BUILD_DIR="$(mktemp -d)"
BIN_DIR="$HOME/.local/bin"
DATA_DIR="${XDG_DATA_HOME:-$HOME/.local/share}"
APP_DIR="$DATA_DIR/applications"
ICON_DIR="$DATA_DIR/icons/hicolor/scalable/apps"
APP_NAME="voltless"
APP="$BIN_DIR/$APP_NAME"

trap 'rm -rf "$BUILD_DIR"' EXIT

git clone --depth 1 "$REPO" "$BUILD_DIR/Voltless"
cd "$BUILD_DIR/Voltless"

cargo build --release

install -d "$BIN_DIR" "$APP_DIR" "$ICON_DIR"
install -m 0755 target/release/airdrop-lan "$APP"
install -m 0644 assets/voltless.svg "$ICON_DIR/$APP_NAME.svg"

cat > "$APP_DIR/$APP_NAME.desktop" <<EOF
[Desktop Entry]
Version=1.0
Type=Application
Name=Voltless
Comment=Send files between Android and Linux
Exec="$APP" %U
TryExec="$APP"
Icon=$APP_NAME
Terminal=false
StartupNotify=true
Categories=Utility;Network;FileTransfer;
EOF

if command -v update-desktop-database >/dev/null 2>&1; then
    update-desktop-database "$APP_DIR" || true
fi

printf '\nVoltless was installed successfully.\n'
printf 'Executable: %s\n' "$APP"
printf 'Desktop entry: %s\n' "$APP_DIR/$APP_NAME.desktop"
printf 'Icon: %s\n' "$ICON_DIR/$APP_NAME.svg"
printf '\nLaunch it from your application menu or run: voltless\n'
printf 'If ~/.local/bin is not in PATH, add it to your shell configuration.\n'
```

The installed executable and desktop-entry file use the same basename:

| Component | Location |
|---|---|
| Executable | `~/.local/bin/voltless` |
| Desktop entry | `~/.local/share/applications/voltless.desktop` |
| SVG application icon | `~/.local/share/icons/hicolor/scalable/apps/voltless.svg` |

If `XDG_DATA_HOME` is set, the desktop entry and icon are installed under that data directory
instead of `~/.local/share`. The desktop launcher uses the executable's absolute path, so it
does not depend on the desktop environment inheriting your shell's `PATH`.

### Build and install from an existing clone

From the root of the cloned Voltless repository:

```bash
cargo build --release

DATA_DIR="${XDG_DATA_HOME:-$HOME/.local/share}"

install -Dm755 target/release/airdrop-lan "$HOME/.local/bin/voltless"
install -Dm644 assets/voltless.svg \
    "$DATA_DIR/icons/hicolor/scalable/apps/voltless.svg"

mkdir -p "$DATA_DIR/applications"
cat > "$DATA_DIR/applications/voltless.desktop" <<EOF
[Desktop Entry]
Version=1.0
Type=Application
Name=Voltless
Comment=Send files between Android and Linux
Exec="$HOME/.local/bin/voltless" %U
TryExec="$HOME/.local/bin/voltless"
Icon=voltless
Terminal=false
StartupNotify=true
Categories=Utility;Network;FileTransfer;
EOF

if command -v update-desktop-database >/dev/null 2>&1; then
    update-desktop-database "$DATA_DIR/applications" || true
fi
```

### Build manually without installing

```bash
cargo build --release
./target/release/airdrop-lan
```

The source binary is named `airdrop-lan` by the current build configuration. The install
commands above rename it to `voltless` when copying it into the user's executable directory.

### Prebuilt release

The GitHub Actions workflow builds the optimized Linux binary and uploads
`voltless-linux-x86_64.tar.gz` with a SHA-256 checksum as a workflow artifact. For tags matching
`v*`, it also attaches both files to a GitHub Release. The packaged binary is dynamically linked
and expects GTK, GLib, BlueZ and D-Bus on the host.

> **Note:** this code base is under active development. Expect rough edges and report build
> errors as issues.

### Android

Push the `Voltless-android-app` folder as a repository root; `.github/workflows/build-apk.yml`
builds `app-release.apk` and uploads it as the `Voltless-release-apk` artifact. Kotlin,
Jetpack Compose (Material 3), `minSdk 29`, `targetSdk 35`, with Shizuku as the only
notable third-party dependency.

---

## Troubleshooting

### Bluetooth won't connect

Run the bundled diagnostic from the laptop. It needs only Python 3 and BlueZ:

```bash
python3 tools/voltless-btdiag.py AA:BB:CC:DD:EE:FF
python3 tools/voltless-btdiag.py AA:BB:CC:DD:EE:FF --probe
```

It prints, step by step, what `bluetoothctl` knows about the phone, which RFCOMM channel the
phone's SDP server reports for Voltless, and the raw reply to a `Hello`. How to read it:

| What you see | What it means |
|---|---|
| `Voltless RFCOMM channel(s): NONE` | The phone is reachable but the app's Bluetooth listener isn't running — open Voltless on the phone |
| `reply to Hello: … "accepted":false` | The phone remembers a different laptop ID. Use a current build (Bluetooth now adopts the new ID), or *Forget* the laptop on the phone once |
| `peer closed the connection` / reset | Neither side sent the first message, or the wrong channel was reached — update both apps to the same version |
| Bytes that aren't JSON on a channel | You are talking to another service on the phone; channels like this are skipped automatically |

### The laptop can't join the hotspot

- Make sure the laptop's Wi-Fi isn't hard-blocked: `rfkill list`.
- The status line shows `nmcli`'s actual error text; a wrong or missing password usually means
  the phone's hotspot credentials couldn't be read — enter them manually under *Settings →
  Hotspot* on Android.
- Some phone vendors hide the real hotspot configuration from Shizuku; the manual SSID/password
  override exists for exactly that case.

### The phone doesn't start its hotspot

Check that Shizuku is running and Voltless is authorised in it (*Settings → Hotspot* shows the
state). Without Shizuku, switch the method to *local-only hotspot* and grant the *Nearby
devices* (Android 13+) or location (older) permission.

---

## Protocol

Control messages are newline-delimited JSON, one object per line, in serde's externally tagged
form (`{"Accept":{"session_id":"…"}}`). The authoritative description is the module comment in
`src/protocol.rs`; `protocol/Protocol.kt` mirrors it field for field.

| Item | Value |
|---|---|
| RFCOMM service UUID | `7b1a9b5c-2b7e-4b9b-9b1a-7f3c1e2d4a01` |
| Wi-Fi control | TCP **51118**, mDNS `_voltless-ctrl._tcp` with TXT `id`, `name`, `transports` |
| Transfer | TCP **51117** |
| Frames | `u32 BE length ‖ ChaCha20-Poly1305(ciphertext ‖ tag)`, ≤ 64 KiB plaintext, empty frame = EOF |
| Nonce | 8-byte LE counter, 3 zero bytes, direction byte (uploader `1`, downloader `0`) |
| Integrity | Receiver sends one ack frame with the lower-case hex SHA-256 it computed |
| Key | 32 random bytes, generated by the uploader, sent only in its initiating message |

| Message | Direction | Purpose |
|---|---|---|
| `Hello` / `HelloAck` | both | Identity exchange on every new channel |
| `SendOffer` | laptop → phone | "I have a file for you" (metadata + key) |
| `ReceiveRequest` | phone → laptop | "I want to push a file to you" (metadata + key + hotspot details) |
| `HotspotStarting` | phone → laptop | Sent *before* the hotspot is up: start scanning now |
| `HotspotInfo` | phone → laptop | The phone's endpoint and, when needed, SSID and password |
| `ReceiveReady` | laptop → phone | The laptop's listening endpoint |
| `Accept` / `Reject` / `Cancel` / `Done` | either | Session outcome; `Reject("hotspot-required")` asks for credentials |

Older builds that don't know `HotspotStarting` ignore it safely.

### Clipboard channel

A second RFCOMM service, `7b1a9b5c-2b7e-4b9b-9b1a-7f3c1e2d4a02`, carries clipboard sync as
newline-delimited JSON (described in `src/clipboard.rs`, mirrored by `clipboard/ClipProtocol.kt`).
Either side may dial; both always listen.

| Message | Direction | Purpose |
|---|---|---|
| `ClipHello` | both | First message: device ID, name, version. Checked against the registered phone |
| `ClipMeta` | sender → receiver | `id`, `kind` (`text` / `image`), `mime` (`text/plain`, `image/png`, `image/jpeg`), `size`, `sha256`, `chunks`, `auto` |
| `ClipChunk` | sender → receiver | `id`, `seq`, base64 data (12 KiB raw per chunk) |
| `ClipAck` | receiver → sender | `ok` and a message; a sync-off receiver acks automatic clips as ignored |

Limits: text ≤ 200 KB, image ≤ 3 MB. Anything else is refused with a `ClipAck`.

---

## Repository layout

```
Voltless-archbook-daemon/        Linux app (Rust, GTK4)
  src/main.rs                    GTK application and UI
  src/controller.rs              Link ladder, handshakes, both transfer flows
  src/bluetooth.rs               BlueZ RFCOMM profile, SDP lookup, direct channels
  src/clipboard.rs  clipsync.rs  Clipboard sync: Bluetooth backend; GTK card + clipboard glue
  src/wifi.rs  wifi_control.rs   NetworkManager (nmcli) and the Wi-Fi control listener
  src/discovery.rs               mDNS advertise / discover
  src/identity.rs  keyring.rs    Persistent device IDs and Secret Service storage
  src/transfer.rs  protocol.rs   Encrypted streaming; wire format
  tools/voltless-btdiag.py       Bluetooth diagnostic

Voltless-android-app/            Android app (Kotlin, Compose)
  protocol/                      ControlMsg and wire constants
  bluetooth/                     RFCOMM listener / connector, control channel
  clipboard/                     Clipboard sync (own RFCOMM service)
  wifi/                          NSD advertise + discover, TCP control link
  hotspot/                       Shizuku bridge, privileged shell service, HotspotManager
  transfer/                      Framing, streaming upload / download, SHA-256
  core/                          TransferEngine, foreground service, prefs, notifications
  ui/                            Home, Settings, theme
```

---

## Current limitations

- Linux and Android only; one registered device at a time; English interface only.
- No resume, folders, multi-file queue or IPv6.
- Hotspot start needs Shizuku (or the local-only fallback); vendors that hide the hotspot
  configuration need the manual SSID/password override.
- The hotspot password is sent over the bonded Bluetooth link, so it is only as confidential
  as that link.
- The sender reads each file twice (once to hash, once to upload) because the receiver needs
  the hash up front.
- The project has not yet been verified end to end on a wide range of hardware.

---

## Licence

Licence to be added by the project owner.

---

<div align="center">
<br>
<sub>Voltless. Bluetooth to wake it, Wi-Fi to move it.</sub>
</div>
