# Voltless

Voltless is a Rust and GTK4 desktop application for Bluetooth-controlled,
temporary Wi-Fi file transfers between Linux and an Android phone.

## Repository layout

```text
Voltless/
├── .github/
│   └── workflows/
│       └── build.yml       # CI build, artifact packaging, tagged releases
├── src/
│   ├── main.rs             # GTK4 application and UI
│   ├── controller.rs       # Coordinates Bluetooth, Wi-Fi and transfers
│   ├── bluetooth.rs        # BlueZ RFCOMM control channel
│   ├── wifi.rs             # NetworkManager (nmcli) integration
│   ├── transfer.rs         # Encrypted streaming and SHA-256 verification
│   ├── protocol.rs         # Bluetooth control-message definitions
│   └── keyring.rs          # Secret Service/keyring integration
├── .gitignore
├── Cargo.toml
└── README.md
```

## Requirements

- Linux with GTK 4.10 or newer
- BlueZ and a Bluetooth adapter
- NetworkManager (`nmcli`)
- A Secret Service implementation, such as GNOME Keyring
- Rust stable toolchain (for building)

On Ubuntu/Debian, install the build dependencies with:

```bash
sudo apt-get install build-essential pkg-config libgtk-4-dev libglib2.0-dev libdbus-1-dev
```

## Build

```bash
cargo build --release
```

The executable is written to `target/release/airdrop-lan`.

Run it with:

```bash
./target/release/airdrop-lan
```

## GitHub Actions artifacts and releases

The workflow in `.github/workflows/build.yml` runs on pushes to `main`, pull
requests, and manual dispatches. It checks formatting, restores a Rust dependency
and build-artifact cache, builds the optimized Linux executable, and uploads
`voltless-linux-x86_64.tar.gz` with a SHA-256 checksum as a workflow artifact.
The cache is keyed using the resolved dependency lockfile; CI generates that file
when it is missing. For reproducible dependency versions across runs, generate
`Cargo.lock` locally and commit it with the application source.

To publish a GitHub Release, push a version tag beginning with `v`, for example:

```bash
git tag v0.1.0
git push origin v0.1.0
```

The workflow attaches the archive and checksum to the corresponding GitHub
Release. The Linux artifact is dynamically linked and expects the runtime GTK,
GLib, BlueZ/D-Bus and other system libraries to be installed on the target
machine; it is not an AppImage or a fully static executable.

## Transfer flow

One persistent Bluetooth RFCOMM control channel (either side may open it; the
newest connection wins) carries newline-delimited JSON messages, each tagged
with a `session_id`. See `src/protocol.rs` for the authoritative description.
Android is always the hotspot provider, Linux always the Wi-Fi client.

**Linux -> Android**

1. Linux hashes the file and sends `SendOffer` (with the session key and a hint
   of its own Wi-Fi address).
2. The phone asks its user, then replies `Accept` and `HotspotInfo` (its
   listening endpoint). If both are on the same network it sends no
   credentials; if Linux cannot reach that endpoint within a few seconds, the
   phone starts its hotspot and sends a second `HotspotInfo` with SSID and
   password, which Linux joins.
3. Linux dials the phone (TCP 51117) and streams ChaCha20-Poly1305 frames.
4. The phone returns a SHA-256 ack; Linux verifies it, then both send `Done`.

**Android -> Linux**

1. The phone sends `ReceiveRequest` (metadata, session key, hotspot details
   and a hint of its own address).
2. Linux auto-accepts, joins the hotspot if it is not already on a shared
   network (if the request had no credentials and the subnets differ, it
   answers `Reject("hotspot-required")` and the phone re-sends with
   credentials), listens on its Wi-Fi address, and replies `ReceiveReady`.
3. The phone dials Linux and uploads; Linux accepts only a connection whose
   first frame authenticates, verifies the SHA-256 and acks.
4. The Wi-Fi connection that was active before is restored on every exit path.

## Current scope

- Linux never starts a hotspot; the Android peer does that.
- Incoming offers are accepted automatically into `~/Downloads` (a numeric
  suffix is added on name collisions).
- The Android peer must implement the same control protocol (see the
  companion `Voltless-master` project).
