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

---

## Round 3: real low-RAM background mode

**Measured by you:** hiding the window still used ~150 MB, the same as the
open window. GTK, the renderer, fonts, the icon theme and the widget tree stay
resident while a window is only hidden, so hiding could never fix it.

### What changed

- **`airdrop-lan --background` is now a separate GTK-free daemon**
  (`src/daemon.rs`). It runs the same controller (Bluetooth, Wi-Fi, transfers)
  and the same clipboard backend, on one small runtime, and never initialises
  GTK or GDK.
- **Closing the window hands over to the daemon.** `main.rs` re-executes the
  program as `--background` (same PID, fresh memory). If a transfer is running
  it hides the window and hands over once the transfer ends.
- **Opening the app again stops the daemon first** and then starts the window.
  `src/instance.rs` does this over a small Unix socket
  (`$XDG_RUNTIME_DIR/airdrop-lan.sock`), so only one process ever owns the
  Bluetooth profiles and port 51118. Launching a second window just raises the
  first, as before.
- **Ctrl+Q** quits completely (no daemon afterwards).
- **Clipboard in the daemon** uses command-line tools instead of GDK:
  `wl-paste`/`wl-copy` (package `wl-clipboard`) on Wayland, `xclip` on X11.
  Changes are pushed by `wl-paste --watch` where the compositor supports it
  (KDE, wlroots) and polled every 2.5 s otherwise (GNOME, X11).
- Received files raise a desktop notification through `notify-send` if present.

### Behaviour differences in background mode

- Images over 3 MB are not synced (the window recompresses them; the daemon has
  no image library). Text, small images and a single small text file all work.
- No clipboard tool installed: file transfer still works, clipboard sync is off,
  and a line on stderr says what to install.
- The window and the daemon restart the phone link when they swap (a second or
  two), so do not expect an open Bluetooth connection to survive the swap.

### Not verified

Nothing was built or measured here. Check with:

    airdrop-lan --background &
    ps -o rss,cmd -p $(pgrep -f 'airdrop-lan --background')

---

## Round 4: Android clipboard in the background (the way KDE Connect / Join do it)

**Problem:** since Android 10 an app can only *read* the clipboard while it has
window focus. Voltless only synced in the background if the privileged
(Shizuku-style) server was running; otherwise copies in other apps were never
sent.

**What other projects do** ([KDE Connect](https://discuss.kde.org/t/kde-connect-clipboard-sync/6422),
[Join](https://joaoapps.com/AutoApps/Help/Info/com.joaomgcd.join/android_10_read_logs.html)):
the app is still *told* that the clipboard changed (only reading is blocked),
and it holds "Display over other apps" (a one-time permission), which lets it
start a briefly focused invisible activity from the background. That activity
reads the clipboard and closes. (They also ask for READ_LOGS via adb; I could
not read their source to see exactly what for, so I did not copy that part.)

**What changed**
- `AndroidManifest.xml`: `SYSTEM_ALERT_WINDOW`.
- `ClipManager`: registers a clipboard-changed listener while the service runs.
  On a change (app not focused, sync on, no privileged server, not our own
  write, screen on) it waits 300 ms and starts `ClipboardSendActivity` with
  `EXTRA_AUTO`. Without the overlay permission it shows a status line instead.
- `ClipboardSendActivity`: with `EXTRA_AUTO` it runs the normal automatic-sync
  path (`onAppFocused`), quietly, then finishes.
- `MainActivity`: tells `ClipManager` when Voltless has focus so the two paths
  never both fire.
- Home screen: "Allow background clipboard sync" button opens the overlay
  permission page; the explanatory text follows the permission state.

**One-time setup on the phone:** tap that button and enable the permission, or
`adb shell appops set moe.shizuku.privileged.api.voltless SYSTEM_ALERT_WINDOW allow`.
On OnePlus also set the app's battery usage to *Unrestricted* and allow
auto-start, otherwise the service (and the listener) gets killed.

**Not verified:** not built or run. Android 14+ tightened background activity
starts; the overlay permission is documented as an exemption, but I could not
test it on your phone. If copies still do not sync, tell me your Android version.

### Round 4b: fixes after your logcat

Your log showed the invisible reader window getting focus for ~36 ms and then
closing, with nothing logged when copying in other apps. Likely causes, fixed:

- **Focus not registered yet.** The reader finished instantly; Android often
  refuses the clipboard read for the first few milliseconds of focus. The
  reader now stays up to ~1 s, retrying every 120 ms until the read is allowed
  (`ReadResult.Denied`, `ClipManager.onAppFocused` now returns whether it is done).
- **Privileged "ready" skipped the new path.** The listener ignored copies when
  Privileged access showed READY, but READY does not mean it can read the
  clipboard (plain shell cannot). It now skips only if the privileged reader
  returned real clipboard data in the last 10 s.
- **Silent failures.** Every decision is now logged under the tag `VoltlessClip`:

      adb logcat -s VoltlessClip:V

  Copy something in another app and you should see "clipboard changed", then
  either "ignored: <reason>" or "starting the clipboard reader".
  "cannot start the reader: 'Display over other apps' is not allowed" means
  the permission is still off.
- `appFocused` is also cleared in `MainActivity.onPause`.
