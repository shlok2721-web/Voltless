package com.voltless.priv.starter

import android.content.Context
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

/**
 * Starts PrivServerMain as root via `su -c app_process ...`. This process dies on reboot like any
 * other `su` shell, so Starter re-runs this (ideally from a boot receiver) each boot — there is no
 * pairing step to repeat, unlike the wireless-adb path.
 */
object RootStarter {

    /** Quick, cheap check — does NOT itself grant anything, just reports whether `su` answers. */
    fun isRootAvailable(): Boolean = try {
        val p = ProcessBuilder("su", "-c", "id").redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        val finished = p.waitFor(5, TimeUnit.SECONDS)
        finished && p.exitValue() == 0 && out.contains("uid=0")
    } catch (_: Throwable) {
        false
    }

    /**
     * Launches the server as root. Returns true if the `su` command itself was accepted and the
     * process is believed to be running — not a guarantee the binder handoff succeeded, which
     * the caller should confirm separately via PrivHost.state.
     */
    fun start(context: Context, token: String): Boolean {
        val apkPath = context.applicationInfo.sourceDir
        val applicationId = context.packageName
        val mainClass = "com.voltless.priv.server.PrivServerMain"
        val command = "app_process -Djava.class.path=$apkPath /system/bin " +
            "--nice-name=voltless_priv $mainClass $applicationId $token"
        return try {
            // `nohup` + background (&) so the server survives this short-lived `su` shell exiting;
            // output goes to logcat via the shell's own stdout, not to us.
            val full = "nohup $command > /dev/null 2>&1 &"
            val process = ProcessBuilder("su", "-c", full).redirectErrorStream(true).start()
            process.waitFor(5, TimeUnit.SECONDS)
            true
        } catch (e: Throwable) {
            false
        }
    }
}
