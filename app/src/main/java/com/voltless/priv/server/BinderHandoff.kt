package com.voltless.priv.server

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import com.voltless.priv.IPrivService
import com.voltless.priv.PrivPolicy

/**
 * A raw Binder object cannot cross processes over a socket or a file — only a real Binder
 * transaction preserves it. We don't have an app Context in this process to call bindService(),
 * so instead we go the other way: build a privileged Context by reflecting into ActivityThread
 * (same trick as the old shell-context helper), then deliver the server's binder to the app
 * inside the extras Bundle of an explicit broadcast Intent. Bundle.putBinder() plus a real
 * Context.sendBroadcast() is ordinary, documented Android IPC — the Bundle (and the live Binder
 * inside it) travels through system_server via a genuine Binder transaction, so the reference
 * the app receives is valid and callable. The broadcast is explicit (set to PrivServerReceiver's
 * component) and carries a one-time token, so PrivServerReceiver can reject a handoff it didn't
 * ask for even though the receiver itself isn't exported.
 */
object BinderHandoff {
    private const val ATTEMPTS = 5
    private const val RETRY_DELAY_MS = 1_500L

    fun send(applicationId: String, token: String, service: IPrivService): Boolean {
        val context = privilegedContext() ?: return false
        repeat(ATTEMPTS) { attempt ->
            try {
                val intent = Intent(PrivPolicy.ACTION_BINDER_HANDOFF)
                    .setClassName(applicationId, "com.voltless.priv.PrivServerReceiver")
                    .putExtra(PrivPolicy.EXTRA_TOKEN, token)
                    .putExtra(PrivPolicy.EXTRA_UID, android.os.Process.myUid())
                val extras = Bundle().apply { putBinder(PrivPolicy.EXTRA_BINDER, service.asBinder()) }
                intent.putExtras(extras)
                context.sendBroadcast(intent)
                return true
            } catch (e: Throwable) {
                System.err.println("voltless-priv: handoff attempt ${attempt + 1} failed: ${e.message}")
                SystemClock.sleep(RETRY_DELAY_MS)
            }
        }
        return false
    }

    /** Builds a Context with system-level identity, the same way ShellUserService used to. */
    private fun privilegedContext(): Context? = try {
        val activityThread = Class.forName("android.app.ActivityThread")
        val current = runCatching {
            activityThread.getMethod("currentActivityThread").invoke(null)
        }.getOrNull() ?: activityThread.getMethod("systemMain").invoke(null)
        activityThread.getMethod("getSystemContext").invoke(current) as Context
    } catch (e: Throwable) {
        System.err.println("voltless-priv: could not build a system context: ${e.message}")
        null
    }
}
