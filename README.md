# Voltless for Android

Android counterpart of the Voltless Linux app: send and receive files with your laptop over encrypted Wi-Fi, coordinated by Bluetooth. Android is always the hotspot; Linux is always the Wi-Fi client.

* Kotlin, Jetpack Compose (Material 3), min SDK 29, target SDK 35. No extra networking libraries.
* Share files from any app (**Share → Voltless**) or use **Send file** in the app.
* **Clipboard sync** with the laptop over a dedicated Bluetooth RFCOMM link (never Wi-Fi): text up to 200 KB, images up to 3 MB. See below.
* Hotspot control is the Shizuku/TetheringManager implementation from ConnectTimer (`hotspot/ShellUserService.kt`), with `startLocalOnlyHotspot()` as an optional fallback.

## First run

1. Pair the laptop with the phone in Android's Bluetooth settings (Linux Voltless must be running).
2. Open Voltless → grant permissions → **Settings → Laptop → Choose laptop**.
3. For the hotspot: start Shizuku, then Settings → Hotspot → *Grant*. (Or pick the local-only method.)
4. Tap **Send file**. Incoming files from the laptop show a prompt/notification; they are saved to *Downloads/Voltless* or a folder you choose.

## Clipboard sync

Separate RFCOMM service (`7b1a9b5c-2b7e-4b9b-9b1a-7f3c1e2d4a02`), independent of the file-transfer control channel, so it never touches Wi-Fi or the hotspot and cannot delay a transfer.

* **Laptop to phone:** whatever the laptop copies is applied to the phone's clipboard, in the background. Images are handed to other apps through a `FileProvider` (`res/xml/clip_file_paths.xml`).
* **Phone to laptop:** Android only lets an app *read* the clipboard while it has focus, so: copies are sent automatically while Voltless is on screen (switch on the Home card), the notification's **Send clipboard** button opens an invisible activity that reads and sends it, **Send clipboard now** on the Home card, and **Share > Voltless** on selected text sends that text.
* Limits: text 200 KB (a single small UTF-8 text file counts as text), images 3 MB (PNG/JPEG as-is, anything else or anything larger is re-encoded as JPEG). Video and other files are refused. Clips Android marks as sensitive (password managers) are never sent automatically.
* Only the registered laptop is served: the device must be bonded and its address or device ID must match.

Code: `clipboard/` (`ClipProtocol`, `ClipboardAccess`, `ClipManager`, `ClipboardSendActivity`).

## Build (GitHub Actions only)

Push the contents of this folder as the repository root; `.github/workflows/build-apk.yml` builds `app-release.apk` (signed with the debug key, like ConnectTimer) and uploads it as the `Voltless-release-apk` artifact. No Gradle wrapper jar is included; CI uses Gradle 8.9.

## Layout

```
protocol/    ControlMsg (serde-compatible JSON, mirrors src/protocol.rs), constants
bluetooth/   RFCOMM listener/connector, newline-JSON channel
clipboard/   clipboard sync (own RFCOMM service): protocol, clipboard read/apply, link manager
hotspot/     Shizuku bridge + ShellUserService, HotspotManager (Shizuku / local-only)
transfer/    ChaCha20-Poly1305 framing, streaming upload/download, SHA-256
core/        TransferEngine (both flows), service, notifications, prefs, storage, net helpers
ui/          Home, Settings, theme
```

Read `docs/COMPATIBILITY.md` for the protocol mapping, hotspot limitations and security review. The protocol is now identical to the current Linux sources (`src/protocol.rs`).
