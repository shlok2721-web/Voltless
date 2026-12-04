# Voltless as a Shizuku service provider

Voltless's privileged server (the `voltless_priv` process, shell uid 2000 or root) now also speaks
Shizuku's real server protocol (`moe.shizuku.server.IShizukuService`, API v13). Apps built on
`dev.rikka.shizuku:api` should see it as a running Shizuku.

## Why apps said "Shizuku is not running" before

Shizuku clients never look for a package or call a provider on the manager. They *wait* for the
server to push its binder into a provider that the client app itself declares
(`<client package>.shizuku`, method `sendBinder`). Voltless's old server only handed its binder to
Voltless, so no client ever received one. The package name was never the problem.

## What was added

| Piece | File |
|---|---|
| Shizuku AIDL contract (copied verbatim, MIT) | `app/src/main/aidl/moe/shizuku/server/*.aidl`, `moe/shizuku/api/BinderContainer.java` |
| `IShizukuService` implementation (attach, permission, newProcess, transactRemote, user services, props) | `priv/shizuku/ShizukuServer.kt` |
| Pushes the binder to every app requesting `moe.shizuku.manager.permission.API_V23`, at start and when an app process starts | `priv/shizuku/BinderSender.kt` |
| Hidden-API helpers (provider call as shell, uid observer, startActivity) | `priv/shizuku/Sys.kt` |
| Stored allow/deny decisions | `priv/shizuku/ShizukuConfig.kt` (`/data/local/tmp/voltless_shizuku_<uid>.json`) |
| `Shizuku.newProcess` | `priv/shizuku/RemoteProcessHolder.kt` |
| `Shizuku.bindUserService` (runs inside the server process) | `priv/shizuku/UserServices.kt` |
| Permission prompt, revoke list | `priv/ui/ShizukuConsentActivity.kt`, "Shizuku apps" in Privilege setup |
| Server re-attaches to the app after the app process restarts | `PrivProvider` method `attachServer` (uid 2000/0 only) |

Application id is now `moe.shizuku.privileged.api.voltless`. Clients do not depend on it; change it
in `app/build.gradle.kts` if you prefer (also update `PrivApi.kt` / `priv-api` manifest `queries`).

## Behaviour to know

* Setup must be re-run once after installing this build; a new server also kills any older
  `voltless_priv` process.
* A client is only attached once per process. If an app was already open, open it again or tap
  **Resend to apps**.
* Allowed apps get full shell-level power (that is what Shizuku is). Review the list under
  Privilege setup > Shizuku apps.
* User services run in the server process, not a separate one, so a crashing one stops the server.
* Not implemented: Sui, `getApplications` (the Shizuku manager's own list), force-stop on revoke.
* Uid-observer transaction codes and `getContentProviderExternal` / `IContentProvider.call`
  signatures were written from AOSP and upstream Shizuku, per Android 10-15, and not run.
  Server logs go through logcat tag `VoltlessShizuku`.
