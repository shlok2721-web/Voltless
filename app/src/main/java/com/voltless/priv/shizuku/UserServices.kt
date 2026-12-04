package com.voltless.priv.shizuku

import android.content.ComponentName
import android.content.Context
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.Parcel
import com.voltless.priv.server.BinderHandoff
import moe.shizuku.server.IShizukuServiceConnection
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ConcurrentHashMap

/**
 * Shizuku "user services" (`Shizuku.bindUserService`). Upstream spawns a separate app_process per
 * service; this loads the client's service class straight out of the client's APK and runs it
 * inside the Voltless server process instead. Same uid and the same IBinder contract for the
 * client, but a crashing service takes the server down with it.
 */
internal class UserServices {
    private class Record(
        val key: String,
        val owner: String,
        val versionCode: Int,
        val daemon: Boolean,
        val binder: IBinder,
    ) {
        val connections = CopyOnWriteArrayList<IShizukuServiceConnection>()
    }

    private val records = ConcurrentHashMap<String, Record>()

    // Argument keys (ShizukuApiConstants).
    private val argComponent = "shizuku:user-service-arg-component"
    private val argTag = "shizuku:user-service-arg-tag"
    private val argVersion = "shizuku:user-service-arg-version-code"
    private val argNoCreate = "shizuku:user-service-arg-no-create"
    private val argDaemon = "shizuku:user-service-arg-daemon"
    private val argRemove = "shizuku:user-service-remove"
    private val destroyTransaction = 16777115

    private fun keyOf(uid: Int, args: Bundle): Pair<String, ComponentName>? {
        args.classLoader = ComponentName::class.java.classLoader
        val component = args.getParcelable<ComponentName>(argComponent) ?: return null
        return "$uid|${component.flattenToString()}|${args.getString(argTag, "")}" to component
    }

    fun add(conn: IShizukuServiceConnection, args: Bundle, callingUid: Int, ownerPackages: List<String>): Int {
        val (key, component) = keyOf(callingUid, args) ?: return -1
        val version = args.getInt(argVersion, 1)
        val noCreate = args.getBoolean(argNoCreate, false)
        val daemon = args.getBoolean(argDaemon, true)

        val existing = records[key]
        if (existing != null && (existing.versionCode == version || version < 1)) {
            attach(existing, conn)
            return 0
        }
        if (noCreate) return if (existing != null) existing.versionCode else -1
        if (existing != null) destroy(existing)

        if (component.packageName !in ownerPackages) return -1 // a client may only start its own classes

        val binder = try {
            instantiate(component)
        } catch (t: Throwable) {
            android.util.Log.w("VoltlessShizuku", "user service ${component.flattenToString()} failed", t)
            return -1
        }
        val record = Record(key, component.packageName, version, daemon, binder)
        records[key] = record
        try {
            binder.linkToDeath({ records.remove(key, record); record.connections.forEach { runCatching { it.died() } } }, 0)
        } catch (_: Throwable) {
        }
        attach(record, conn)
        return 0
    }

    private fun attach(record: Record, conn: IShizukuServiceConnection) {
        record.connections.add(conn)
        try {
            conn.asBinder().linkToDeath({
                record.connections.remove(conn)
                if (!record.daemon && record.connections.isEmpty()) destroy(record)
            }, 0)
        } catch (_: Throwable) {
        }
        runCatching { conn.connected(record.binder) }
    }

    fun remove(conn: IShizukuServiceConnection, args: Bundle, callingUid: Int): Int {
        val (key, _) = keyOf(callingUid, args) ?: return 1
        val record = records[key] ?: return 1
        record.connections.remove(conn)
        if (args.getBoolean(argRemove, true)) destroy(record)
        return 0
    }

    fun removeAllFor(packages: Collection<String>) {
        records.values.filter { it.owner in packages }.forEach { destroy(it) }
    }

    private fun destroy(record: Record) {
        records.remove(record.key, record)
        val data = Parcel.obtain()
        try {
            data.writeInterfaceToken(record.binder.interfaceDescriptor ?: "")
            record.binder.transact(destroyTransaction, data, null, IBinder.FLAG_ONEWAY)
        } catch (_: Throwable) {
        } finally {
            data.recycle()
        }
        record.connections.forEach { runCatching { it.died() } }
        record.connections.clear()
    }

    private fun instantiate(component: ComponentName): IBinder {
        val system = BinderHandoff.privilegedContext() ?: throw IllegalStateException("no system context")
        val ctx = system.createPackageContext(
            component.packageName, Context.CONTEXT_INCLUDE_CODE or Context.CONTEXT_IGNORE_SECURITY
        )
        val cls = ctx.classLoader.loadClass(component.className)
        val instance = try {
            cls.getConstructor(Context::class.java).newInstance(ctx)
        } catch (_: NoSuchMethodException) {
            cls.getDeclaredConstructor().also { it.isAccessible = true }.newInstance()
        }
        return instance as? IBinder ?: throw IllegalStateException("${component.className} is not a Binder")
    }

    @Suppress("unused")
    private val keepBinder = Binder::class.java
}
