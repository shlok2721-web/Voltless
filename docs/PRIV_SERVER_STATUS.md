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

## Fixed since the first build attempt
The first pass pinned a guessed, non-existent Maven coordinate (`io.github.muntashirakon:...:2.1.0`),
which is why CI failed at `:app:checkReleaseDuplicateClasses` unable to resolve it. Looked this up
properly this time (web search, not memory): the library is **`com.github.MuntashirAkon:libadb-android:1.0.1`**,
published via **JitPack**, not Maven Central — `settings.gradle.kts` now adds the JitPack repository,
and `app/build.gradle.kts` pins the corrected coordinate plus `com.github.MuntashirAkon:sun-security-android:1.1`
(needed to mint the self-signed certificate the library requires — see below).

`AdbPairingStarter.kt`'s pairing/connect/shell calls are now written against the library's actual,
documented API (its README and issue tracker), not a guess:
- `VoltlessAdbConnectionManager` — a concrete `AbsAdbConnectionManager` subclass backed by
  whatever `PrivKeyStore` currently holds (the library requires you to supply your own key +
  certificate rather than generating one internally).
- `CertGenerator` — mints the self-signed certificate via the exact `sun.security.x509` recipe
  the library's own README shows.
- `manager.pair(host, port, code)`, `manager.connect(host, port)`, and
  `manager.openStream("shell:<command>")` (adb's own non-interactive one-shot form — the service
  string itself carries the command, so no separate "write to the stream" step is needed; a plain
  `openStream("shell:")` with no command would instead open an interactive shell).

**One thing I still could not verify:** the exact Java package the library's classes live in
(`import io.github.muntashirakon.adb.AdbStream` at the top of `AdbPairingStarter.kt`, and the
`AbsAdbConnectionManager` import in `VoltlessAdbConnectionManager.kt`) — I confirmed the class and
method *names* from the library's docs, but not its package layout for the exact `1.0.1` tag.
If those imports don't resolve, Android Studio's "add import" on the red `AdbStream` /
`AbsAdbConnectionManager` references will find the right package in a couple of clicks — this is a
much smaller gap than the stubs the first draft had.

Also worth a quick check before you build: confirm `1.0.1` is still the latest tag at
`github.com/MuntashirAkon/libadb-android` — it's what every source I could find referenced, but I
couldn't browse its releases page directly to confirm nothing newer has shipped since.

## Test matrix from the handoff doc (unchanged)
Android 11, 13, 14+; rooted and unrooted; reboot behaviour; wireless debugging off. On your
(unrooted) device, start with: pairing from cold, reconnect after re-opening the app without a
reboot, then reconnect after a reboot with wireless debugging manually switched back on.
