# Built-in privilege server — implementation status

Everything below is written, not compiled or tested (per the handoff doc). You'll need to build
it and work through the one genuinely unverified piece before it runs. This targets the
wireless-debugging (shell UID 2000) path as the primary target — root is wired up too, as an
optional fast path, but is inert on a non-rooted device and not the thing to debug first.

## Done
- `IPrivService` AIDL (`app/src/main/aidl/com/voltless/priv/`), shared with the `priv-api` module.
- `PrivServiceImpl` — your exact hotspot logic (`setHotspot`/`getHotspotConfig`/`getHotspotState`/
  `exec`) carried over unchanged from the old `ShellUserService`, now on `IPrivService`, plus
  `getUid`, `getVersion`, `transactRemote` (generic ServiceManager pass-through, byte-marshalled,
  allow-listed).
- `PrivServerMain` — `app_process` entry point; `BinderHandoff` delivers the server's binder to
  the app process via a token-guarded explicit broadcast (a real Binder transaction end to end,
  not a socket — sockets can't carry a live Binder reference).
- `RootStarter` — `su -c app_process ...`. Inert if `isRootAvailable()` is false, which it will be
  on your device; `PrivStarter` falls through to wireless adb automatically.
- `AdbPairingStarter` — mDNS discovery of `_adb-tls-pairing._tcp` / `_adb-tls-connect._tcp`,
  pairing-code notification (RemoteInput), and the shape of pair/connect/run-command. **See "Needs
  your attention" below — this is the one real gap.**
- `PrivKeyStore` — adb key pair, Keystore-wrapped at rest.
- `PrivStarter` — root-then-adb orchestration, boot persistence bookkeeping.
- `BootReceiver` — re-elevates automatically on boot, but only for the root path (wireless
  debugging itself is switched off by the OS every reboot, so there's nothing to silently resume
  there — the app will show `NEEDS_PERMISSION` and a "Setup" button until the user re-enables it).
- `PrivProvider` + `RestrictedPrivService` + `AccessStore` + `ConsentActivity` +
  `ConsentCoordinator` — the "other apps can request access" path: consent dialog, per-app
  read-only/full scope, live revocation (checked on every call, not just at grant time), and an
  audit log (`CallLog`) surfaced in `PrivSetupActivity`.
- `priv-api` module — a separate Gradle module another app can depend on to call
  `PrivApi.requestAccess(context)` without touching Voltless's own code.
- `ShizukuBridge.kt` rewritten with the exact same public surface (`status`, `init`, `refresh`,
  `requestPermission`, `isReady`, `call`), so `HotspotManager.kt`, `Radios.kt` and
  `SettingsScreen.kt` needed no logic changes — just the `ShizukuBridge.init(this)` one-liner in
  `VoltlessApp.kt` and a couple of user-facing strings that used to say "Shizuku app".
- Manifest/Gradle updated: `rikka.shizuku` provider/deps removed, `com.voltless.priv.PrivProvider`
  + receivers + activities added, `priv-api` module included, adb client dependency added (see
  below).

## Needs your attention before this runs
**`AdbPairingStarter.pair()` / `.connect()` / `AdbShellSession` are stubs that throw
`NotImplementedError`.** The pairing/connect/auth wire protocol itself is not reimplemented by
hand here — that's a real, security-sensitive protocol in its own right, and the plan all along
was to lean on an existing library rather than rewrite it (same reasoning as forking vs.
rewriting Shizuku). The code is written against the public API shape of
`io.github.muntashirakon:libadb-android` (`AdbPairingClient`, `AdbConnectionManager`), with
`// CHECK:` comments at every call into it, because I don't have general internet access in this
sandbox to confirm the library's exact method names/signatures or even that `2.1.0` is a real,
current version. To finish this part:
1. Confirm the dependency in `app/build.gradle.kts` resolves, and check the current version.
2. Open `AdbPairingStarter.kt` in Android Studio; each `CHECK:` comment says what's expected —
   autocomplete/compiler errors should get you to the real method names quickly.
3. Replace the three `NotImplementedError` throws with real calls. `AdbShellSession` is a thin
   wrapper by design, specifically so this is a small, contained edit.

Nothing else in the app depends on the exact shape of that library — everything above and below
it (discovery, the pairing notification, key storage, the command string, the binder handoff)
should not need to change.

## Test matrix from the handoff doc (unchanged)
Android 11, 13, 14+; rooted and unrooted; reboot behaviour; wireless debugging off. On your
(unrooted) device, start with: pairing from cold, reconnect after re-opening the app without a
reboot, then reconnect after a reboot with wireless debugging manually switched back on.
