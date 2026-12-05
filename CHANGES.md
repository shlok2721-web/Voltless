# Voltless connection / clipboard fixes

Nothing was built or compiled. Please build both projects and watch for compile errors first.

## Root causes found
1. **Clipboard and file transfer dialled Bluetooth at the same time.** BlueZ and Android's stack handle one connect/SDP at a time, so overlapping dials failed or stalled. On a combo Wi-Fi/BT card a BT page also steals air time from Wi-Fi.
2. **Phone started a hotspot just because the control link fell back to Bluetooth.** That does not mean the laptop is off your Wi-Fi, and an unneeded hotspot can knock the phone off that Wi-Fi. This is why a transfer went "Bluetooth first" and not straight over the shared Wi-Fi.
3. **Laptop probed RFCOMM channels 1..30** on the phone (including the new clipboard service) on every failed attempt.
4. **Clipboard clips were dropped** after one failed dial (30 s silence, clip lost forever). The laptop also aborted its clipboard dial if `Device.Connect` failed, and depended on the keyring (can stall) to find the phone.
5. **Too-fast polling:** `nmcli` rescans every 1.2 s, status checks every 300 ms (several processes each), a fixed 800 ms join retry loop.
6. **Single short shots:** laptop tried the phone's shared-network endpoint once (4 s) while the phone gave up after 8 s.

## Android (Voltless-master)
- `BtManager`: global `exclusiveDial` lock plus 400 ms settle; used by control link and clipboard. A bonded registered laptop is the only device dialled.
- `TransferEngine`: `obtainChannel()` is single-flight (second request reuses the first); no eager hotspot after a BT fallback when a shared Wi-Fi address exists; direct-wait 8 s -> 12 s.
- `WifiControlManager`: fast path 3 s, discovery 6 s (returns early when found), two dial tries per address, NSD "already active" resolve retry.
- `ClipManager`: newest clip is queued and retried (6/12/24/48 s back-off), waits while a transfer is running, sends the moment a link appears, uses the shared dial lock, logs/reports rejected links.
- `VoltlessApp`: wires `clip.transferBusy`.

## Linux (Voltless)
- `bluetooth.rs`: global `with_bt_dial` lock (+400 ms settle), `TRANSFER_ACTIVE` flag, `device.connect()` now best-effort, `LAST_CONTROL_CHANNEL`.
- `controller.rs`: RFCOMM probing limited to SDP channels, last good channel, then 1..=12 only on the second round and only if SDP gave nothing, never the clipboard channel; Wi-Fi dial skips link-local addresses, 2 rounds, 14 s cap; shared-network connect retries for 7 s; transfers set `TransferGuard`; phone BT address saved to identity registry.
- `clipboard.rs`: no up-front `Device.Connect`; dial under the shared lock; address lookup is identity-first, keyring last with 3 s timeout; clips stay queued with back-off and give-up after 4 tries/150 s; waits during transfers.
- `wifi.rs`: `nmcli ... --rescan no`, scan burst paced (2.5 s then 4.5 s), join retry back-off, connect check every 1 s.
- `discovery.rs`: mDNS browse returns as soon as the registered phone resolves.
- `identity.rs`: `set_bt_address`.

## Known limits
- Android 10+ blocks background clipboard reads, so phone->laptop auto-sync only works while the app is focused, via the share/notification action, or with the privileged (Shizuku-style) reader set up.
- Both devices must be re-paired/registered as before; the phone app must be updated too, since the clipboard service lives in the new APK.

## Round 2: background running and "Connection timed out (os error 110)"
- **Keeps running without a window (Linux):** closing the window now only hides it; the Bluetooth/Wi-Fi/clipboard backend keeps going. Launching the program again brings the window back instead of starting a second backend. Quit with Ctrl+Q.
- **`airdrop-lan --background`** starts with no window (for autostart). `tools/voltless-autostart.desktop` is a ready autostart entry (copy to `~/.config/autostart/`). In this mode the software (cairo) renderer is used to save memory.
- **Lower RAM:** the main backend runtime uses 2 worker threads (was one per CPU core, 12 on a 5600H), the clipboard runtime 1; idle helper threads exit after 2 s.
- **Error 110 fix:** TCP keepalive (first probe 25 s, then every 10 s, 3 misses) and a 45 s user timeout on the Wi-Fi control sockets, so a vanished phone is noticed in about a minute. `socket2` was added to `Cargo.toml` (it is already a dependency of tokio).
- **Automatic reconnect:** after a drop the laptop reconnects by itself in the background (30 s, 60 s, 2 min, then every 5 min), never during a transfer.
- Not done: no system-tray icon (needs an extra dependency and varies by desktop). Use the autostart entry; the window reopens by launching the app again.
