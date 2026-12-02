# airdrop-lan

Minimal Rust + GTK4 app for Bluetooth-controlled, temporary Wi-Fi file
transfer between Linux and an Android phone.

## Layout

```
src/
  main.rs       GTK4 window, settings dialog, wiring UI <-> backend channels
  controller.rs Backend event loop: ties Bluetooth, Wi-Fi, and transfer together
  bluetooth.rs  BlueZ RFCOMM control channel (bluer)
  wifi.rs       nmcli subprocess wrappers (connect/teardown/restore)
  transfer.rs   AEAD-framed, streaming file transfer + SHA-256 verification
  protocol.rs   JSON control messages exchanged over Bluetooth
```

## Transfer flow

1. Sender hashes the file (SHA-256) and checks whether it already has a
   working network IP (`wifi::current_default_iface_ip`).
2. Sender sends `SendOffer` over Bluetooth, including that IP if present.
3. Receiver tries connecting directly to that IP first (fast path). Only if
   that fails does it fall back to standing up a hotspot and sending
   `HotspotInfo` back (fallback path — hotspot *activation* is Android-side
   scope; this Linux app only ever consumes `HotspotInfo`, via `nmcli device
   wifi connect`).
4. Whichever TCP connection results, `transfer::send_file` /
   `transfer::receive_file` streams the file with ChaCha20-Poly1305 framing,
   keyed by a random per-session key that only ever traveled over the
   Bluetooth link (device MAC is never treated as a credential).
5. Receiver sends back its computed SHA-256 as an ack frame; sender verifies
   it matches before reporting success.
6. If a hotspot was used, it's torn down and whatever connection was active
   beforehand is restored.

## This has not been compiled

Per your explicit instruction, no `cargo build`/`cargo check` was run in this
conversation — everything here is first-draft code written from the agreed
architecture and from my knowledge of each crate's API, not verified against
whatever exact versions Cargo resolves. Expect real compiler errors on first
CI run. In rough order of how likely each is to need adjustment:

1. **`bluetooth.rs` — the `bluer` Profile API.** The `register_profile` /
   `ProfileHandle::next()` / `req.accept()` pattern reflects the documented
   shape of `bluer`'s RFCOMM profile support, but this crate's API has
   shifted across versions (0.15 vs 0.17 differ in places). If this doesn't
   compile, check `bluer`'s `rfcomm` module docs for the version Cargo
   actually picked — the *concept* (register a profile under a UUID, receive
   connection requests through the handle, `.accept()` them) should carry
   over even if field/method names differ slightly.
2. **`keyring.rs` — the `secret-service` crate's exact method names**
   (`get_default_collection`, `create_item`, `search_items` signatures).
   Same caveat: concept is right, exact signature may need a small fix.
3. **`main.rs` — `gtk::FileDialog::open()`'s callback signature** and
   `gtk::Dialog` (which newer GTK4 nudges you away from in favor of
   `AlertDialog`/custom windows, but still exists and works).
4. Everything in `wifi.rs` and `transfer.rs` is plain `nmcli` parsing and
   standard Tokio/`chacha20poly1305` usage with no exotic APIs — these are
   the least likely to need changes.

## Not yet implemented (by design, for this milestone)

- Hotspot fallback for **inbound** transfers (phone pushing a file to Linux
  when Linux isn't already reachable) — stubbed with a clear error, since
  triggering Android's hotspot is out of scope until the Android app exists.
- A "receive" button in the UI — incoming `SendOffer`s are currently
  auto-accepted into `~/Downloads`. Worth revisiting once you have a real
  phone to test against and can see whether silent auto-accept is what you
  want.

## Suggested next step

Push this to GitHub, let the Actions workflow run `cargo build`, and paste
me the actual compiler errors — I'll fix them against the real resolved
crate versions rather than guessing further in the dark.
