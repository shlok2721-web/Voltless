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

1. The sender hashes the selected file with SHA-256 and checks whether it
   already has a usable network address.
2. The sender sends a `SendOffer` over the paired Bluetooth RFCOMM channel.
3. The receiver attempts a direct connection first. If that fails, it can use
   hotspot details supplied by the peer to join a temporary network.
4. File data is streamed over TCP in ChaCha20-Poly1305-authenticated frames.
   The per-session key is exchanged over the paired Bluetooth channel.
5. The receiver returns a SHA-256 acknowledgement; the sender verifies it.
6. Temporary network state is cleaned up and the previous connection is
   restored where applicable.

## Current scope

- Inbound hotspot activation is not implemented on Linux; that operation is
  expected to be handled by the Android peer.
- Incoming offers are currently accepted automatically into `~/Downloads`.
- The Android peer application is a separate component and must implement the
  shared control protocol.
