package com.voltless.priv.shizuku

import android.content.pm.PackageManager
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.Parcel
import android.util.Log
import com.voltless.priv.PrivPolicy
import moe.shizuku.api.BinderContainer
import com.voltless.priv.server.PrivServerMain
import java.util.concurrent.Executors

/**
 * Gets this server's binder to the apps that want it, the same way upstream Shizuku does:
 *
 *  - A Shizuku client declares a ContentProvider with authority `<its package>.shizuku`. We call
 *    `sendBinder` on it (as shell/root, which is the only thing its INTERACT_ACROSS_USERS_FULL
 *    guard lets through) with our binder wrapped in a BinderContainer. That is the *only* way a
 *    client ever learns a Shizuku server exists, which is why apps said "Shizuku is not running"
 *    even while Voltless's own server was up.
 *  - Every installed app that requests `moe.shizuku.manager.permission.API_V23` gets it once at
 *    start-up, and again whenever its process starts (uid observer), since the binder is
 *    per-process.
 *  - Voltless's own app process gets the IPrivService binder through PrivProvider the same way,
 *    so it re-attaches even if the app process was killed and restarted.
 */
internal class BinderSender(
    private val server: ShizukuServer,
    private val appId: String,
    private val managerUid: Int,
) {
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "voltless-binder-sender").apply { isDaemon = true } }
    private val seenUids = HashSet<Int>()

    fun start() {
        registerUidObserver()
        sweepAsync()
    }

    fun sweepAsync() {
        worker.execute {
            try { sweep() } catch (t: Throwable) { Log.w(ShizukuServer.TAG, "sweep failed", t) }
        }
    }

    private fun sweep() {
        for (userId in Sys.userIds()) {
            sendToManager(userId)
            for (pi in Sys.installedPackages(PackageManager.GET_PERMISSIONS, userId)) {
                val perms = pi.requestedPermissions ?: continue
                if (ShizukuServer.PERMISSION in perms && pi.packageName != appId) sendToClient(pi.packageName, userId)
            }
        }
    }

    private fun onUidStarted(uid: Int) {
        synchronized(seenUids) { if (!seenUids.add(uid)) return }
        worker.execute {
            try {
                val userId = uid / 100000
                if (managerUid >= 0 && uid % 100000 == managerUid % 100000) {
                    sendToManager(userId)
                    return@execute
                }
                for (pkg in Sys.packagesForUid(uid)) {
                    val perms = Sys.packageInfo(pkg, PackageManager.GET_PERMISSIONS, userId)?.requestedPermissions ?: continue
                    if (ShizukuServer.PERMISSION in perms) { sendToClient(pkg, userId); return@execute }
                }
            } catch (t: Throwable) {
                Log.w(ShizukuServer.TAG, "uid $uid", t)
            }
        }
    }

    private fun onUidGone(uid: Int) {
        synchronized(seenUids) { seenUids.remove(uid) }
    }

    private fun sendToClient(pkg: String, userId: Int, retry: Boolean = true) {
        Sys.allowBackgroundStart(pkg, userId)
        val extras = Bundle().apply {
            putParcelable("moe.shizuku.privileged.api.intent.extra.BINDER", BinderContainer(server))
        }
        val reply = try {
            Sys.callProvider("$pkg.shizuku", userId, "sendBinder", extras)
        } catch (t: Throwable) {
            Log.w(ShizukuServer.TAG, "sendBinder to $pkg failed: ${t.message}")
            null
        }
        if (reply != null) Log.i(ShizukuServer.TAG, "sent binder to $pkg (user $userId)")
        else if (retry) { Thread.sleep(800); sendToClient(pkg, userId, retry = false) }
    }

    private fun sendToManager(userId: Int) {
        val privService = PrivServerMain.service ?: return
        val extras = Bundle().apply { putBinder(PrivPolicy.EXTRA_BINDER, privService.asBinder()) }
        try {
            Sys.callProvider("$appId.priv", userId, PrivPolicy.METHOD_ATTACH_SERVER, extras)
        } catch (t: Throwable) {
            Log.w(ShizukuServer.TAG, "attach to Voltless app failed: ${t.message}")
        }
    }

    // ---- uid observer (IActivityManager.registerUidObserver) --------------------------------------

    private val observerDescriptor = "android.app.IUidObserver"

    private inner class UidObserver : Binder() {
        init { attachInterface(null, observerDescriptor) }

        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            // Transaction order is stable AIDL order: onUidGone, onUidActive, onUidIdle,
            // onUidStateChanged, onUidCachedChanged.
            return when (code) {
                1 -> { data.enforceInterface(observerDescriptor); onUidGone(data.readInt()); true }
                2, 3 -> { data.enforceInterface(observerDescriptor); onUidStarted(data.readInt()); true }
                5 -> {
                    data.enforceInterface(observerDescriptor)
                    val uid = data.readInt()
                    if (data.readInt() == 0) onUidStarted(uid)
                    true
                }
                else -> super.onTransact(code, data, reply, flags)
            }
        }
    }

    private fun registerUidObserver() {
        try {
            val am = Class.forName("android.app.IActivityManager\$Stub")
                .getMethod("asInterface", IBinder::class.java)
                .invoke(null, Sys.serviceBinder("activity"))!!
            // GONE(2) | IDLE(4) | ACTIVE(8) | CACHED(16), cutpoint PROCESS_STATE_UNKNOWN(-1)
            // The framework wants an IUidObserver, not a bare Binder: wrap ours in the AIDL proxy.
            val observer = Class.forName("android.app.IUidObserver\$Stub")
                .getMethod("asInterface", IBinder::class.java).invoke(null, UidObserver())
            with(Sys) { am.rcall("registerUidObserver", observer, 2 or 4 or 8 or 16, -1, Sys.SHELL_PACKAGE) }
        } catch (t: Throwable) {
            Log.w(ShizukuServer.TAG, "registerUidObserver failed; new app processes will only be served after a manual resend", t)
        }
    }
}
