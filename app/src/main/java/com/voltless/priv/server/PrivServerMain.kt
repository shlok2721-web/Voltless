package com.voltless.priv.server

import android.os.Looper
import android.os.Process

/**
 * Started as `app_process -Djava.class.path=<our apk> /system/bin --nice-name=voltless_priv \
 *   com.voltless.priv.server.PrivServerMain <applicationId> <token>`
 * by either RootStarter (via su) or AdbPairingStarter (via an adb shell command), so this runs as
 * uid 2000 (shell) or 0 (root) — never inside the normal app process, and with none of the usual
 * Application/Activity scaffolding: no Context exists yet, which is why BinderHandoff builds one
 * by reflecting into ActivityThread, the same trick the old ShellUserService used for the shell
 * package context.
 *
 * [args] = [applicationId, token]. The token is a random per-setup-run secret (see PrivStarter)
 * that only this process and the app process that just launched it know; it is what lets
 * PrivServerReceiver trust a handoff broadcast instead of a forged one from some other app.
 */
object PrivServerMain {
    /** The running server instance, so the Shizuku layer can hand it to Voltless's app process. */
    @Volatile var service: PrivServiceImpl? = null
        private set

    /** An earlier run (older build, or a previous setup) would otherwise keep serving stale code. */
    private fun killStaleServers() {
        val me = Process.myPid()
        val dirs = java.io.File("/proc").listFiles() ?: return
        for (d in dirs) {
            val pid = d.name.toIntOrNull() ?: continue
            if (pid == me) continue
            val cmd = runCatching { java.io.File(d, "cmdline").readText() }.getOrNull() ?: continue
            // Only real server processes: not the adb/su shell that merely has the command in its argv.
            val isServer = cmd.startsWith("voltless_priv") || cmd.startsWith("app_process") || cmd.startsWith("/system/bin/app_process")
            if (isServer && cmd.contains("com.voltless.priv.server.PrivServerMain")) runCatching { Process.killProcess(pid) }
        }
    }

    @JvmStatic
    fun main(args: Array<String>) {
        if (args.size < 2) {
            System.err.println("usage: PrivServerMain <applicationId> <token>")
            return
        }
        val applicationId = args[0]
        val token = args[1]
        val uid = Process.myUid()

        killStaleServers()
        Looper.prepareMainLooper()

        val service = PrivServiceImpl(runningAsUid = uid)
        this.service = service

        // Deliver our binder to the app process. Retries a few times since, on the wireless-adb
        // path, the app may still be cold-starting in response to the same setup tap.
        val handedOff = BinderHandoff.send(applicationId, token, service)
        if (!handedOff) {
            System.err.println("voltless-priv: could not hand off binder to $applicationId, exiting")
            return
        }

        // Speak Shizuku's protocol too, so other apps see this as a Shizuku service provider.
        // Never allowed to take the hotspot server down if it fails to start.
        try {
            com.voltless.priv.shizuku.Sys.waitForServices()
            val managerUid = com.voltless.priv.shizuku.Sys.packageUid(applicationId, 0)
            val shizuku = com.voltless.priv.shizuku.ShizukuServer(applicationId, managerUid)
            service.shizuku = shizuku
            shizuku.start()
        } catch (t: Throwable) {
            System.err.println("voltless-priv: Shizuku layer failed to start: $t")
        }

        System.err.println("voltless-priv: server running as uid=$uid, version=${service.getVersion()}")
        Looper.loop()
    }
}
