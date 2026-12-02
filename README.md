# Voltless for Android

Android counterpart of the Voltless Linux app: send and receive files with your laptop over encrypted Wi-Fi, coordinated by Bluetooth. Android is always the hotspot; Linux is always the Wi-Fi client.

* Kotlin, Jetpack Compose (Material 3), min SDK 29, target SDK 35. No extra networking libraries.
* Share files from any app (**Share → Voltless**) or use **Send file** in the app.
* Hotspot control is the Shizuku/TetheringManager implementation from ConnectTimer (`hotspot/ShellUserService.kt`), with `startLocalOnlyHotspot()` as an optional fallback.

## First run

1. Pair the laptop with the phone in Android's Bluetooth settings (Linux Voltless must be running).
2. Open Voltless → grant permissions → **Settings → Laptop → Choose laptop**.
3. For the hotspot: start Shizuku, then Settings → Hotspot → *Grant*. (Or pick the local-only method.)
4. Tap **Send file**. Incoming files from the laptop show a prompt/notification; they are saved to *Downloads/Voltless* or a folder you choose.

## Build (GitHub Actions only)

Push the contents of this folder as the repository root; `.github/workflows/build-apk.yml` builds `app-release.apk` (signed with the debug key, like ConnectTimer) and uploads it as the `Voltless-release-apk` artifact. No Gradle wrapper jar is included; CI uses Gradle 8.9.

## Layout

```
protocol/    ControlMsg (serde-compatible JSON), constants
bluetooth/   RFCOMM listener/connector, newline-JSON channel
hotspot/     Shizuku bridge + ShellUserService, HotspotManager (Shizuku / local-only)
transfer/    ChaCha20-Poly1305 framing, streaming upload/download, SHA-256
core/        TransferEngine (both flows), service, notifications, prefs, storage, net helpers
ui/          Home, Settings, theme
```

Read `docs/COMPATIBILITY.md` for the protocol mapping, hotspot limitations, security review and the **Linux-side changes still required** (notably handling `HotspotInfo` for Android-initiated transfers).
