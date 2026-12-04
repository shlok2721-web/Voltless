package com.voltless.priv.shizuku

import android.content.ComponentName
import android.content.Intent
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.Parcel
import android.os.RemoteException
import android.system.Os
import android.util.Log
import com.voltless.priv.server.BinderHandoff
import moe.shizuku.server.IRemoteProcess
import moe.shizuku.server.IShizukuApplication
import moe.shizuku.server.IShizukuService
import moe.shizuku.server.IShizukuServiceConnection
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Implements Shizuku's real server protocol (`moe.shizuku.server.IShizukuService`, API v13) so
 * that unmodified Shizuku clients (anything using `dev.rikka.shizuku:api`) see Voltless as
 * Shizuku: [BinderSender] pushes this binder into each client's `<package>.shizuku` provider, the
 * client attaches, asks the user for permission through Voltless's consent screen, and then can
 * run shell commands, call system services through ShizukuBinderWrapper, and bind user services.
 *
 * Wire behaviour follows upstream Shizuku 13.x (Apache-2.0 / MIT, RikkaApps).
 */
class ShizukuServer(
    private val appId: String,
    private val managerUid: Int,
) : IShizukuService.Stub() {

    companion object {
        const val TAG = "VoltlessShizuku"
        const val SERVER_VERSION = 13
        const val SERVER_PATCH_VERSION = 6
        const val DESCRIPTOR = "moe.shizuku.server.IShizukuService"
        const val PERMISSION = "moe.shizuku.manager.permission.API_V23"
        const val CONSENT_ACTIVITY = "com.voltless.priv.ui.ShizukuConsentActivity"
        const val ACTION_REQUEST = "com.voltless.priv.ACTION_SHIZUKU_REQUEST"
        const val EXTRA_NONCE = "nonce"
        private const val BINDER_TRANSACTION_TRANSACT = 1
        private const val PENDING_TTL_MS = 5 * 60_000L
    }

    private class Client(
        val uid: Int,
        val pid: Int,
        val app: IShizukuApplication,
        val packageName: String,
        val apiVersion: Int,
    ) {
        @Volatile var allowed = false

        fun dispatch(requestCode: Int, allowed: Boolean) {
            val reply = Bundle().apply { putBoolean("shizuku:request-permission-reply-allowed", allowed) }
            try {
                app.dispatchRequestPermissionResult(requestCode, reply)
            } catch (t: Throwable) {
                Log.w(TAG, "dispatchRequestPermissionResult failed for $packageName", t)
            }
        }
    }

    private class Pending(val uid: Int, val pid: Int, val requestCode: Int, val packageName: String, val at: Long)

    private val myUid = Os.getuid()
    private val clients = CopyOnWriteArrayList<Client>()
    private val pending = ConcurrentHashMap<String, Pending>()
    private val config = ShizukuConfig(File("/data/local/tmp/voltless_shizuku_$myUid.json"))
    private val userServices = UserServices()
    private val sender = BinderSender(this, appId, managerUid)

    fun start() = sender.start()

    fun resendBinders() = sender.sweepAsync()

    private fun appIdOf(uid: Int) = uid % 100000

    private fun isManager(uid: Int) = managerUid >= 0 && appIdOf(uid) == appIdOf(managerUid)

    private fun find(uid: Int, pid: Int): Client? = clients.firstOrNull { it.uid == uid && it.pid == pid }

    private fun requireClient(uid: Int, pid: Int): Client =
        find(uid, pid) ?: throw IllegalStateException("Not an attached Shizuku client (uid=$uid pid=$pid)")

    /** Throws unless the caller is us, the Voltless app, or an attached client the user allowed. */
    private fun enforceCalling(func: String) {
        val uid = Binder.getCallingUid()
        val pid = Binder.getCallingPid()
        if (uid == myUid || pid == Os.getpid() || isManager(uid)) return
        val client = find(uid, pid) ?: throw SecurityException("Permission Denial: $func from pid=$pid is not an attached client")
        if (!client.allowed) throw SecurityException("Permission Denial: $func from pid=$pid requires permission")
    }

    private fun enforceManager(func: String) {
        val uid = Binder.getCallingUid()
        if (Binder.getCallingPid() == Os.getpid() || isManager(uid)) return
        throw SecurityException("Permission Denial: $func is manager-only")
    }

    // ---- IShizukuService ---------------------------------------------------------------------

    override fun getVersion(): Int {
        enforceCalling("getVersion")
        return SERVER_VERSION
    }

    override fun getUid(): Int {
        enforceCalling("getUid")
        return myUid
    }

    override fun checkPermission(permission: String): Int {
        enforceCalling("checkPermission")
        return Sys.checkSelfPermission(permission)
    }

    override fun newProcess(cmd: Array<String>?, env: Array<String>?, dir: String?): IRemoteProcess {
        enforceCalling("newProcess")
        if (cmd == null || cmd.isEmpty()) throw IllegalArgumentException("empty command")
        val process = try {
            Runtime.getRuntime().exec(cmd, env, if (dir != null) File(dir) else null)
        } catch (e: java.io.IOException) {
            throw IllegalStateException(e.message)
        }
        val token = find(Binder.getCallingUid(), Binder.getCallingPid())?.app?.asBinder()
        return RemoteProcessHolder(process, token)
    }

    override fun getSELinuxContext(): String {
        enforceCalling("getSELinuxContext")
        return Sys.selinuxContext()
    }

    override fun getSystemProperty(name: String, defaultValue: String): String {
        enforceCalling("getSystemProperty")
        return try { Sys.getSystemProperty(name, defaultValue) } catch (t: Throwable) { throw IllegalStateException(t.message) }
    }

    override fun setSystemProperty(name: String, value: String) {
        enforceCalling("setSystemProperty")
        try { Sys.setSystemProperty(name, value) } catch (t: Throwable) { throw IllegalStateException(t.message) }
    }

    override fun addUserService(conn: IShizukuServiceConnection, args: Bundle): Int {
        enforceCalling("addUserService")
        val uid = Binder.getCallingUid()
        return userServices.add(conn, args, uid, Sys.packagesForUid(uid))
    }

    override fun removeUserService(conn: IShizukuServiceConnection, args: Bundle): Int {
        enforceCalling("removeUserService")
        return userServices.remove(conn, args, Binder.getCallingUid())
    }

    override fun requestPermission(requestCode: Int) {
        val uid = Binder.getCallingUid()
        val pid = Binder.getCallingPid()
        if (uid == myUid || pid == Os.getpid()) return
        val client = requireClient(uid, pid)
        if (client.allowed) { client.dispatch(requestCode, true); return }
        if (config.get(uid) and ShizukuConfig.FLAG_DENIED != 0) { client.dispatch(requestCode, false); return }
        askUser(client, requestCode)
    }

    override fun checkSelfPermission(): Boolean {
        val uid = Binder.getCallingUid()
        val pid = Binder.getCallingPid()
        if (uid == myUid || pid == Os.getpid()) return true
        return requireClient(uid, pid).allowed
    }

    override fun shouldShowRequestPermissionRationale(): Boolean {
        val uid = Binder.getCallingUid()
        val pid = Binder.getCallingPid()
        if (uid == myUid || pid == Os.getpid()) return true
        requireClient(uid, pid)
        return config.get(uid) and ShizukuConfig.FLAG_DENIED != 0
    }

    override fun attachApplication(application: IShizukuApplication?, args: Bundle?) {
        if (application == null || args == null) return
        val packageName = args.getString("shizuku:attach-package-name") ?: return
        val apiVersion = args.getInt("shizuku:attach-api-version", -1)
        val uid = Binder.getCallingUid()
        val pid = Binder.getCallingPid()

        if (packageName !in Sys.packagesForUid(uid)) {
            throw SecurityException("Request package $packageName does not belong to uid $uid")
        }

        var client = find(uid, pid)
        if (client == null) {
            client = Client(uid, pid, application, packageName, apiVersion)
            client.allowed = config.get(uid) and ShizukuConfig.FLAG_ALLOWED != 0
            clients.add(client)
            val c = client
            try { application.asBinder().linkToDeath({ clients.remove(c) }, 0) } catch (_: Throwable) { clients.remove(c) }
        }
        Log.i(TAG, "attachApplication: $packageName uid=$uid pid=$pid allowed=${client.allowed}")

        val reply = Bundle().apply {
            putInt("shizuku:attach-reply-uid", myUid)
            // apiVersion == -1 is a v12.2 client that uses the new transact framing but old attach.
            putInt("shizuku:attach-reply-version", if (apiVersion == -1) 12 else SERVER_VERSION)
            putString("shizuku:attach-reply-secontext", Sys.selinuxContext())
            putInt("shizuku:attach-reply-patch-version", SERVER_PATCH_VERSION)
            putBoolean("shizuku:attach-reply-permission-granted", client.allowed)
            putBoolean("shizuku:attach-reply-should-show-request-permission-rationale", false)
        }
        try { application.bindApplication(reply) } catch (t: Throwable) { Log.w(TAG, "bindApplication", t) }
    }

    override fun exit() {
        enforceManager("exit")
        System.exit(0)
    }

    override fun attachUserService(binder: IBinder?, options: Bundle?) {
        // Only used by upstream's out-of-process user services; ours run in-process.
        enforceManager("attachUserService")
    }

    override fun dispatchPackageChanged(intent: Intent?) {}

    override fun isHidden(uid: Int): Boolean = false

    override fun dispatchPermissionConfirmationResult(requestUid: Int, requestPid: Int, requestCode: Int, data: Bundle?) {
        enforceManager("dispatchPermissionConfirmationResult")
        data ?: return
        applyDecision(
            requestUid, requestPid, requestCode,
            data.getBoolean("shizuku:request-permission-reply-allowed"),
            data.getBoolean("shizuku:request-permission-reply-is-onetime"),
        )
    }

    override fun getFlagsForUid(uid: Int, mask: Int): Int {
        enforceManager("getFlagsForUid")
        return config.get(uid) and mask
    }

    override fun updateFlagsForUid(uid: Int, mask: Int, value: Int) {
        enforceManager("updateFlagsForUid")
        setAllowed(uid, value and ShizukuConfig.FLAG_ALLOWED != 0)
    }

    // ---- transactRemote (ShizukuBinderWrapper) and old-style attach ---------------------------------

    @Throws(RemoteException::class)
    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (code == BINDER_TRANSACTION_TRANSACT) {
            data.enforceInterface(DESCRIPTOR)
            transactRemote(data, reply, flags)
            return true
        }
        if (code == 14) { // attachApplication from API <= v12
            data.enforceInterface(DESCRIPTOR)
            val binder = data.readStrongBinder()
            val packageName = data.readString()
            val args = Bundle().apply {
                putString("shizuku:attach-package-name", packageName)
                putInt("shizuku:attach-api-version", -1)
            }
            attachApplication(IShizukuApplication.Stub.asInterface(binder), args)
            reply?.writeNoException()
            return true
        }
        return super.onTransact(code, data, reply, flags)
    }

    private fun transactRemote(data: Parcel, reply: Parcel?, flags: Int) {
        enforceCalling("transactRemote")
        val target = data.readStrongBinder()
        val targetCode = data.readInt()
        val client = find(Binder.getCallingUid(), Binder.getCallingPid())
        val targetFlags = if (client != null && client.apiVersion >= 13) data.readInt() else flags

        val newData = Parcel.obtain()
        try {
            newData.appendFrom(data, data.dataPosition(), data.dataAvail())
            val id = Binder.clearCallingIdentity()
            try {
                target.transact(targetCode, newData, reply, targetFlags)
            } finally {
                Binder.restoreCallingIdentity(id)
            }
        } finally {
            newData.recycle()
        }
    }

    // ---- permission UI ------------------------------------------------------------------------------

    private fun askUser(client: Client, requestCode: Int) {
        val now = System.currentTimeMillis()
        pending.entries.removeIf { now - it.value.at > PENDING_TTL_MS }
        val nonce = UUID.randomUUID().toString()
        pending[nonce] = Pending(client.uid, client.pid, requestCode, client.packageName, now)

        val userId = client.uid / 100000
        val intent = Intent()
            .setComponent(ComponentName(appId, CONSENT_ACTIVITY))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NEW_DOCUMENT or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            .putExtra(EXTRA_NONCE, nonce)
        if (Sys.startActivity(intent, userId)) return

        // Could not open the screen directly; ask the app to raise a notification instead.
        try {
            val ctx = BinderHandoff.privilegedContext()
            ctx?.sendBroadcast(
                Intent(ACTION_REQUEST).setClassName(appId, "com.voltless.priv.ShizukuRequestReceiver")
                    .putExtra(EXTRA_NONCE, nonce)
            )
        } catch (t: Throwable) {
            Log.w(TAG, "could not notify Voltless about a permission request", t)
            pending.remove(nonce)
            client.dispatch(requestCode, false)
        }
    }

    private fun applyDecision(uid: Int, pid: Int, requestCode: Int, allowed: Boolean, onetime: Boolean) {
        val records = clients.filter { it.uid == uid }
        val pkgs = records.map { it.packageName }
        for (r in records) {
            r.allowed = allowed
            if (r.pid == pid) r.dispatch(requestCode, allowed)
        }
        if (!onetime) {
            config.update(
                uid, pkgs, ShizukuConfig.MASK_PERMISSION,
                if (allowed) ShizukuConfig.FLAG_ALLOWED else ShizukuConfig.FLAG_DENIED,
            )
        }
    }

    // ---- called by Voltless's own UI through IPrivService ---------------------------------------------

    /** JSON {"package","uid"} for a pending request, or "" if the nonce is unknown/expired. */
    fun pendingInfo(nonce: String): String {
        val p = pending[nonce] ?: return ""
        if (System.currentTimeMillis() - p.at > PENDING_TTL_MS) { pending.remove(nonce); return "" }
        return JSONObject().put("package", p.packageName).put("uid", p.uid).toString()
    }

    fun resolve(nonce: String, allowed: Boolean, onetime: Boolean) {
        val p = pending.remove(nonce) ?: return
        applyDecision(p.uid, p.pid, p.requestCode, allowed, onetime)
    }

    fun setAllowed(uid: Int, allowed: Boolean) {
        val records = clients.filter { it.uid == uid }
        val pkgs = (records.map { it.packageName } + config.packagesOf(uid)).distinct()
        for (r in records) r.allowed = allowed
        if (!allowed) userServices.removeAllFor(pkgs)
        config.update(
            uid, pkgs, ShizukuConfig.MASK_PERMISSION,
            if (allowed) ShizukuConfig.FLAG_ALLOWED else ShizukuConfig.FLAG_DENIED,
        )
    }

    /** Forgets the stored decision for [uid] so the app is asked again next time. */
    fun forget(uid: Int) {
        for (r in clients.filter { it.uid == uid }) r.allowed = false
        config.update(uid, null, ShizukuConfig.MASK_PERMISSION, 0)
    }

    /** JSON array of apps that have a stored decision or are attached right now. */
    fun listClients(): String {
        val uids = (config.uids() + clients.map { it.uid }).toSortedSet()
        val arr = JSONArray()
        for (uid in uids) {
            val live = clients.filter { it.uid == uid }
            val pkgs = (live.map { it.packageName } + config.packagesOf(uid)).distinct()
            val flags = config.get(uid)
            arr.put(
                JSONObject().put("uid", uid).put("packages", JSONArray(pkgs))
                    .put("allowed", live.any { it.allowed } || flags and ShizukuConfig.FLAG_ALLOWED != 0)
                    .put("denied", flags and ShizukuConfig.FLAG_DENIED != 0)
                    .put("connected", live.isNotEmpty())
            )
        }
        return arr.toString()
    }
}
