package com.voltless.priv

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Intent
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import java.util.UUID

/**
 * Exported so other apps can reach it (this is the whole point — see the handoff doc's "giving
 * other apps access" section), but it only ever gives out a RestrictedPrivService wrapper, never
 * PrivHost's real binder, and every call is re-checked against AccessStore, not just at grant
 * time. Modelled loosely on Shizuku's own provider contract (a single `call()` method returning
 * the binder in a Bundle) so the shape is familiar, but this is Voltless's own protocol, not a
 * byte-for-byte reimplementation of Shizuku's internal one — a third-party app needs to use the
 * `priv-api` module (or speak this same small `call()` contract) to talk to it, it will not work
 * with an unmodified Shizuku client library.
 */
class PrivProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val result = Bundle()
        if (method == PrivPolicy.METHOD_ATTACH_SERVER) return attachServer(extras)
        if (method != METHOD_REQUEST_ACCESS) {
            result.putString(KEY_STATUS, STATUS_UNKNOWN_METHOD)
            return result
        }

        val ctx = context ?: return result.apply { putString(KEY_STATUS, STATUS_NOT_READY) }
        val packageName = callingPackage
        if (packageName == null) {
            result.putString(KEY_STATUS, STATUS_DENIED)
            return result
        }
        val callingUid = Binder.getCallingUid()

        var grant = AccessStore.lookup(ctx, packageName)
        if (grant == null) {
            // Record the request first, before anything can fail, so it always shows up in
            // Privilege setup > Access requests for the user to authorize (even if the server
            // isn't running yet or the popup can't be shown from the background).
            if (PendingRequests.add(ctx, packageName)) notifyPending(ctx, packageName)
        }

        if (!waitForHost()) {
            result.putString(KEY_STATUS, STATUS_NOT_READY)
            return result
        }

        if (grant == null) {
            grant = askUser(ctx, packageName)
        }
        if (grant == null) {
            result.putString(KEY_STATUS, STATUS_DENIED)
            return result
        }

        val wrapper = RestrictedPrivService(ctx, packageName, callingUid)
        result.putBinder(KEY_BINDER, wrapper)
        result.putString(KEY_STATUS, STATUS_GRANTED)
        result.putString(KEY_SCOPE, grant.scope.id)
        return result
    }

    /**
     * The privileged server calls this (through ActivityManager, as shell or root) to hand us its
     * binder — at start-up and again whenever this app's process starts. The caller's uid is
     * enforced by the kernel, so only uid 2000/0 can ever get through; any other app is refused.
     */
    private fun attachServer(extras: Bundle?): Bundle {
        val result = Bundle()
        val caller = Binder.getCallingUid()
        if (caller != 2000 && caller != 0) {
            result.putString(KEY_STATUS, STATUS_DENIED)
            return result
        }
        val binder = extras?.getBinder(PrivPolicy.EXTRA_BINDER)
        if (binder != null && binder.pingBinder()) {
            PrivHost.attach(binder)
            result.putString(KEY_STATUS, STATUS_GRANTED)
        }
        return result
    }

    /** Gives a just-launched wireless-adb or root server a moment to attach after setup. */
    private fun waitForHost(): Boolean {
        if (PrivHost.isAlive()) return true
        val deadline = System.currentTimeMillis() + PrivPolicy.ATTACH_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            if (PrivHost.isAlive()) return true
            Thread.sleep(200)
        }
        return false
    }

    /**
     * Tries to pop up ConsentActivity (Android usually blocks that from the background, so it is
     * best-effort), then waits for the user to decide — either in that popup or in the Access
     * requests list in Privilege setup. Both write to AccessStore / PendingRequests, which is what
     * this polls. On timeout the request simply stays pending; the app's next call succeeds once
     * the user has authorized it.
     */
    private fun askUser(ctx: android.content.Context, packageName: String): GrantedApp? {
        val requestId = UUID.randomUUID().toString()
        runCatching {
            ctx.startActivity(
                Intent(ctx, com.voltless.priv.ui.ConsentActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    .putExtra(com.voltless.priv.ui.ConsentActivity.EXTRA_REQUEST_ID, requestId)
                    .putExtra(com.voltless.priv.ui.ConsentActivity.EXTRA_PACKAGE_NAME, packageName)
            )
        }
        val deadline = System.currentTimeMillis() + PrivPolicy.CONSENT_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            AccessStore.lookup(ctx, packageName)?.let { return it }
            if (!PendingRequests.contains(ctx, packageName)) return null // user denied
            Thread.sleep(300)
        }
        return null
    }

    private fun notifyPending(ctx: android.content.Context, packageName: String) {
        runCatching {
            val nm = ctx.getSystemService(android.app.NotificationManager::class.java)
            nm.createNotificationChannel(
                android.app.NotificationChannel(
                    REQUEST_CHANNEL, "Access requests", android.app.NotificationManager.IMPORTANCE_HIGH
                )
            )
            val open = android.app.PendingIntent.getActivity(
                ctx, 0,
                Intent(ctx, com.voltless.priv.ui.PrivSetupActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT
            )
            val label = runCatching {
                ctx.packageManager.getApplicationLabel(ctx.packageManager.getApplicationInfo(packageName, 0)).toString()
            }.getOrDefault(packageName)
            val n = androidx.core.app.NotificationCompat.Builder(ctx, REQUEST_CHANNEL)
                .setSmallIcon(android.R.drawable.stat_sys_warning)
                .setContentTitle("$label wants privileged access")
                .setContentText("Tap to allow or deny in Voltless.")
                .setContentIntent(open)
                .setAutoCancel(true)
                .build()
            nm.notify(packageName.hashCode(), n)
        }
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?) = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0

    companion object {
        private const val REQUEST_CHANNEL = "voltless_priv_requests"
        const val METHOD_REQUEST_ACCESS = "requestAccess"
        const val KEY_STATUS = "status"
        const val KEY_BINDER = "binder"
        const val KEY_SCOPE = "scope"
        const val STATUS_GRANTED = "granted"
        const val STATUS_DENIED = "denied"
        const val STATUS_NOT_READY = "not_ready" // Voltless hasn't completed "Setup privilege" yet
        const val STATUS_UNKNOWN_METHOD = "unknown_method"
    }
}
