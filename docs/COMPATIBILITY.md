# Voltless Android — compatibility, limits and required Linux changes

Written against the `Voltless.tar.xz` sources (`protocol.rs`, `bluetooth.rs`, `wifi.rs`, `transfer.rs`, `controller.rs`).
Nothing in this repo has been compiled or run; treat the first CI build as the first test.

## 1. Wire compatibility (implemented as-is, no protocol changes)

| Item | Android implementation |
|---|---|
| RFCOMM UUID | `7b1a9b5c-2b7e-4b9b-9b1a-7f3c1e2d4a01` (`Wire.SERVICE_UUID`). Android both *listens* (`listenUsingRfcommWithServiceRecord`) and *connects* (`createRfcommSocketToServiceRecord`), because Linux does both (`connect_profile` + `accept_incoming`). |
| Control messages | One JSON object per line, serde *externally tagged*: `{"SendOffer":{"session_id":…,"filename":…,"size":…,"sha256":…,"endpoint":{"ip":null\|"x","port":51117},"key":[32 ints]}}`. All 8 variants parse and serialise (`Protocol.kt`). `key` is an array of 32 numbers 0–255; `endpoint.ip` is `null` when absent. |
| TCP | port 51117, frames = `u32 BE length ‖ ChaCha20-Poly1305(ct‖tag)`, no AAD, ≤ 64 KiB plaintext, empty frame = EOF. |
| Nonce | `8-byte LE counter ‖ 000 ‖ direction` (uploader = 1, downloader = 0); counters start at 0 per direction. |
| Ack | downloader sends one frame (dir 0, counter 0) containing the lower-case hex SHA-256 it computed; uploader compares to its own hash. |
| Hash | SHA-256, lower-case hex. |

### Who is TCP server / client (mirrors `controller.rs`)

| Case | Android | Linux |
|---|---|---|
| Android sends, any path | TCP **server** on 51117 | TCP client (connects to `endpoint.ip`) |
| Linux sends, fast path (Linux has an IP on a subnet Android is attached to) | TCP **client** → Linux listener | server |
| Linux sends, hotspot path | TCP **server** on 51117 (sent in `HotspotInfo`) | client, after joining the hotspot |

`ReceiveRequest` / `ReceiveReady` are parsed but not used: Android answers `ReceiveRequest` with `Reject`. Both directions use `SendOffer`.

## 2. Connection logic

Android → Linux: connect RFCOMM → `SendOffer` (endpoint = running-hotspot IP, else current Wi-Fi IP if "reuse Wi-Fi" is on, else `null`) → wait `Accept` → wait 6 s for Linux to connect directly (Situation A) → otherwise ensure hotspot, send `HotspotInfo`, wait ≤ 75 s for Linux to join and connect (Situation B) → stream → verify ack → `Done` → stop hotspot **only if this transfer started it**.

Linux → Android: accept RFCOMM → validate offer → user accepts (or auto-accept) → `Accept` → if Linux's IP is on a local subnet, connect to it (Situation A) → else bind 51117, ensure hotspot, send `HotspotInfo`, wait for Linux (Situation B) → receive, verify, ack → `Done` → cleanup.

An already-running hotspot is reused and never stopped. A direct-connect attempt is the only "is Linux really on my hotspot" test available without reading ARP (blocked for apps on Android 10+).

## 3. Hotspot API decision (changed from the original brief)

You asked for the hotspot to be driven exactly as in ConnectTimer, so the default is **Shizuku + TetheringManager** (`ShellUserService`, code carried over unchanged, plus a new `getHotspotConfig()` that reads the SoftAP SSID/passphrase). Consequences you should know about:

* This is the *normal* hotspot, not `LocalOnlyHotspot`. It uses the SSID/password configured in Android settings and, if mobile data is on, Linux will get internet through it. The original brief said not to do this; the newer instruction overrides it.
* Shizuku must be running (it stops on reboot on non-rooted phones).
* `startLocalOnlyHotspot()` is also implemented as a fallback (Settings → Hotspot → method). It needs no Shizuku, retains the `LocalOnlyHotspotReservation` for the whole transfer, and reads real SSID/passphrase, but needs *Nearby devices* (Android 13+) or *Location* (≤ 12) permission, and some OEMs (notably Samsung/Xiaomi variants) refuse it or drop the phone's own Wi-Fi client while it runs.
* On OEMs that keep the hotspot config outside AOSP (e.g. One UI), `getSoftApConfiguration()` may return a default config that differs from the real one. Use the optional manual SSID/password override in that case (stored with an Android Keystore key).
* Nothing is hard-coded: hotspot IP is found from the live AP interface (`ap*`, `swlan*`, `wlan1+`, excluding the Wi-Fi client interface).

## 4. Gaps in the Linux side (changes needed)

1. **Inbound hotspot fallback is missing** (`handle_incoming`). After `Accept`, if `endpoint.ip` is `None` or the connect fails it returns an error. Android-initiated transfers with no shared network therefore fail. Required: after `Accept`, run the direct attempt with a ~4 s timeout, and in parallel/after it read the control channel for `HotspotInfo`; on receipt call `wifi::snapshot_active_connection()`, `wifi::connect_to_hotspot(ssid, password)`, `TcpStream::connect(endpoint)`, then receive, then `disconnect_hotspot` + `restore_connection`.
2. **No connect timeout.** `TcpStream::connect` in both directions can block ~2 minutes on an unreachable IP; wrap in `tokio::time::timeout(Duration::from_secs(4), …)`. In `do_send` this matters because Android's `HotspotInfo` arrives while a stale direct attempt may still be pending.
3. **`current_default_iface_ip()` returns any connected interface** (Ethernet, VPN…). Linux then advertises an IP Android cannot reach; Android handles this (subnet check) but Linux should prefer the IP of the Wi-Fi device when known.
4. **Control channel is one-shot.** `handle_incoming` reads a single message and `do_send` drops the stream afterwards, so "Bluetooth stays connected" holds only at the ACL level; each transfer opens a new RFCOMM channel. Android supports both styles. Also, an *idle* RFCOMM connection from Android blocks Linux's controller loop (it is awaited inside the select branch), so Android never holds idle channels open.
5. **`ReceiveRequest` / `ReceiveReady`** are unhandled on Linux and unused on Android. Either implement a "pull" UI on both sides or delete them from `protocol.rs`.
6. **Auto-accept into `~/Downloads`** with `create_new(true)`: a name collision aborts the transfer. Consider unique-suffixing and a user prompt.
7. **`Reconnect` button** opens and immediately drops an RFCOMM channel; the phone sees an empty connection (handled quietly).
8. Linux does not read the control channel during TCP transfer, so it never sees `Cancel`; Android's closing of the TCP socket is what stops it (works, but slower to surface).
9. Minor: `receive_file` sends the ack before comparing to the announced hash (fine, sender detects mismatch); `Done` is sent after the peer may have closed (harmless).

## 5. Security review

* RFCOMM sockets are *secure* sockets: Android requires an encrypted, authenticated (bonded) link, and Voltless drops any connection whose remote device is not the registered one **and** bonded. The per-session key therefore only travels over a link-key-authenticated channel. The MAC address is used to *select* the device; trust comes from the bond.
* Pairing alone is still not application-level authentication: any app on the paired laptop that speaks the UUID can send offers. Android mitigates by asking the user to accept each incoming file (auto-accept is opt-in), validating session id (UUID), SHA-256 format, size and file name (path components and control characters stripped).
* TCP side: the key is random per session and 32 bytes. As receiver, Android only accepts a connection whose **first frame authenticates**, so port scanners/other hosts are dropped and the accept loop continues. As sender, Android cannot authenticate the client before sending (the protocol has no client hello), but it only ever sends AEAD ciphertext and the transfer fails unless the final ack matches; a hostile connection can cause a failed transfer (DoS) but not disclosure. Recommended protocol v2: a client-hello frame (own direction byte, e.g. 2) sent by the connecting side before any data.
* Frames are reordered/replayed-safe via counters; there is no session-level binding of the file name (it is only in the Bluetooth message).
* The control channel is only as confidential as the Bluetooth link; hotspot passwords are sent over it.
* No cleartext Wi-Fi payloads, no internet access required, no broad storage permission (MediaStore *Downloads/Voltless* or a SAF folder you choose).

## 6. Android restrictions handled / not handled

* Android 10+: Bluetooth cannot be enabled silently; the app fires `ACTION_REQUEST_ENABLE`. Android 12+: `BLUETOOTH_CONNECT`. Android 13+: `POST_NOTIFICATIONS`, `NEARBY_WIFI_DEVICES`.
* Foreground service type `connectedDevice` keeps the RFCOMM listener and active transfers alive; it stops itself when "Listen" is off and nothing is running. Android 12+ forbids starting it from the background, so it is started from the UI (and from notification actions of the running service).
* Process death mid-transfer cannot be resumed (no resume support in the protocol); the hotspot started by Voltless would remain until you use *Settings → Turn hotspot off now*.
* Hotspot start time via Shizuku is device-dependent (typically 3–10 s) plus the time Linux needs to join.
* Not implemented: multi-file queue, resume, folder transfer, IPv6.
