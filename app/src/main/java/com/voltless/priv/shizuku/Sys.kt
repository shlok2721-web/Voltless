package com.voltless.priv.shizuku

import android.content.AttributionSource
import android.content.Intent
import android.content.pm.PackageInfo
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.IInterface
import android.system.Os
import java.lang.reflect.InvocationTargetException

/**
 * Hidden-API access for the privileged server. This only ever runs inside the app_process server
 * (uid 2000 or 0), where the runtime is not subject to the hidden-API blocklist, so plain
 * reflection works — the same assumption the hotspot code in PrivServiceImpl already makes.
 *
 * Every wrapper tolerates the signature drift between Android 10 and 15 by matching a method by
 * name + argument count and converting Int -> Long where the framework widened a parameter.
 */
internal object Sys {
    const val SHELL_PACKAGE = "com.android.shell"

    // ---- generic reflection ---------------------------------------------------------------

    /** Calls the first public method called [name] whose parameters accept [args]. */
    fun Any.rcall(name: String, vararg args: Any?): Any? {
        for (m in javaClass.methods) {
            if (m.name != name || m.parameterTypes.size != args.size) continue
            val converted = convert(m.parameterTypes, args) ?: continue
            try {
                m.isAccessible = true
                return m.invoke(this, *converted)
            } catch (e: InvocationTargetException) {
                throw e.targetException
            }
        }
        throw NoSuchMethodException("$name/${args.size} on ${javaClass.name}")
    }

    private fun convert(types: Array<Class<*>>, args: Array<out Any?>): Array<Any?>? {
        val out = arrayOfNulls<Any?>(args.size)
        for (i in types.indices) {
            val t = types[i]
            val a = args[i]
            if (a == null) {
                if (t.isPrimitive) return null
                out[i] = null
            } else if (t == java.lang.Long.TYPE && a is Number) {
                out[i] = a.toLong()
            } else if (t == Integer.TYPE && a is Int) {
                out[i] = a
            } else if (t == java.lang.Boolean.TYPE && a is Boolean) {
                out[i] = a
            } else if (!t.isPrimitive && t.isInstance(a)) {
                out[i] = a
            } else {
                return null
            }
        }
        return out
    }

    // ---- system services --------------------------------------------------------------------

    fun serviceBinder(name: String): IBinder? =
        Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java)
            .invoke(null, name) as? IBinder

    private fun stub(iface: String, service: String): Any {
        val binder = serviceBinder(service) ?: throw IllegalStateException("service '$service' unavailable")
        return Class.forName("$iface\$Stub").getMethod("asInterface", IBinder::class.java)
            .invoke(null, binder)!!
    }

    private val pm: Any get() = stub("android.content.pm.IPackageManager", "package")
    private val am: Any get() = stub("android.app.IActivityManager", "activity")

    fun waitForServices() {
        for (name in arrayOf("package", "activity", "user", "appops")) {
            var tries = 0
            while (serviceBinder(name) == null && tries++ < 60) Thread.sleep(1000)
        }
    }

    // ---- packages and users ------------------------------------------------------------------

    fun packagesForUid(uid: Int): List<String> = try {
        (pm.rcall("getPackagesForUid", uid) as? Array<*>)?.filterIsInstance<String>() ?: emptyList()
    } catch (_: Throwable) {
        emptyList()
    }

    fun packageInfo(pkg: String, flags: Int, userId: Int): PackageInfo? = try {
        pm.rcall("getPackageInfo", pkg, flags, userId) as? PackageInfo
    } catch (_: Throwable) {
        null
    }

    @Suppress("UNCHECKED_CAST")
    fun installedPackages(flags: Int, userId: Int): List<PackageInfo> = try {
        val slice = pm.rcall("getInstalledPackages", flags, userId)
        (slice?.rcall("getList") as? List<PackageInfo>) ?: emptyList()
    } catch (_: Throwable) {
        emptyList()
    }

    fun packageUid(pkg: String, userId: Int): Int = try {
        (pm.rcall("getPackageUid", pkg, 0, userId) as? Int) ?: -1
    } catch (_: Throwable) {
        -1
    }

    fun userIds(): List<Int> {
        return try {
            val um = stub("android.os.IUserManager", "user")
            val raw = try {
                um.rcall("getUsers", true, true, true)
            } catch (_: NoSuchMethodException) {
                um.rcall("getUsers", true)
            }
            val users = raw as List<*>
            val ids = users.mapNotNull { u -> u?.javaClass?.getField("id")?.getInt(u) }
            if (ids.isEmpty()) listOf(0) else ids
        } catch (_: Throwable) {
            listOf(0)
        }
    }

    // ---- misc server-side queries ---------------------------------------------------------------

    fun checkSelfPermission(permission: String): Int =
        am.rcall("checkPermission", permission, Os.getpid(), Os.getuid()) as Int

    fun getSystemProperty(name: String, default: String): String =
        Class.forName("android.os.SystemProperties")
            .getMethod("get", String::class.java, String::class.java).invoke(null, name, default) as String

    fun setSystemProperty(name: String, value: String) {
        Class.forName("android.os.SystemProperties")
            .getMethod("set", String::class.java, String::class.java).invoke(null, name, value)
    }

    fun selinuxContext(): String = try {
        java.io.File("/proc/self/attr/current").readText().trim { it <= ' ' }
    } catch (_: Throwable) {
        "u:r:shell:s0"
    }

    // ---- delivering a binder to another app's ContentProvider --------------------------------------

    /**
     * Lets a background app be started/woken by the provider lookup below. Best effort only.
     */
    fun allowBackgroundStart(pkg: String, userId: Int) {
        try {
            val di = stub("android.os.IDeviceIdleController", "deviceidle")
            try {
                di.rcall("addPowerSaveTempWhitelistApp", pkg, 30_000L, userId, 316 /* REASON_SHELL */, "shell")
            } catch (_: NoSuchMethodException) {
                di.rcall("addPowerSaveTempWhitelistApp", pkg, 30_000L, userId, "shell")
            }
        } catch (_: Throwable) {
        }
    }

    /**
     * Calls [method] on the provider with [authority] in [userId] (which also starts that app's
     * process if needed) as shell/root. Returns the reply, or null if the provider is missing,
     * dead, or refused. Used both to push Shizuku's binder to client apps ("sendBinder") and to
     * re-attach this server to Voltless's own app process ("attachServer").
     */
    fun callProvider(authority: String, userId: Int, method: String, extras: Bundle): Bundle? {
        val holder = try {
            am.rcall("getContentProviderExternal", authority, userId, null, authority)
        } catch (_: NoSuchMethodException) {
            am.rcall("getContentProviderExternal", authority, userId, null)
        } ?: return null
        val provider = holder.javaClass.getField("provider").get(holder) ?: return null
        try {
            if (!(provider as IInterface).asBinder().pingBinder()) return null
            return providerCall(provider, authority, method, extras)
        } finally {
            try {
                am.rcall("removeContentProviderExternalAsUser", authority, null, userId)
            } catch (_: Throwable) {
                try {
                    am.rcall("removeContentProviderExternal", authority, null)
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun providerCall(provider: Any, authority: String, method: String, extras: Bundle): Bundle? {
        val sdk = Build.VERSION.SDK_INT
        return when {
            sdk >= 31 -> {
                val source = AttributionSource.Builder(Os.getuid()).setPackageName(null).build()
                provider.rcall("call", source, authority, method, null, extras)
            }
            sdk == 30 -> provider.rcall("call", null, null, authority, method, null, extras)
            else -> provider.rcall("call", null, authority, method, null, extras)
        } as? Bundle
    }

    // ---- starting an activity as the shell ----------------------------------------------------------

    /** Starts [intent] as com.android.shell (exempt from background-activity-start limits). */
    fun startActivity(intent: Intent, userId: Int): Boolean {
        for (service in arrayOf("activity_task", "activity")) {
            try {
                val iface = if (service == "activity_task") "android.app.IActivityTaskManager" else "android.app.IActivityManager"
                val target = stub(iface, service)
                for (m in target.javaClass.methods) {
                    if (m.name != "startActivityAsUser") continue
                    val args = fill(m.parameterTypes, intent, userId)
                    m.isAccessible = true
                    val result = m.invoke(target, *args) as? Int ?: continue
                    if (result >= 0) return true
                }
            } catch (_: Throwable) {
            }
        }
        return false
    }

    private fun fill(types: Array<Class<*>>, intent: Intent, userId: Int): Array<Any?> {
        var strings = 0
        val lastInt = types.indexOfLast { it == Integer.TYPE }
        return Array(types.size) { i ->
            val t = types[i]
            when {
                t == Intent::class.java -> intent
                t == String::class.java -> if (strings++ == 0) SHELL_PACKAGE else null
                t == Integer.TYPE -> if (i == lastInt) userId else 0
                t == java.lang.Long.TYPE -> 0L
                t == java.lang.Boolean.TYPE -> false
                else -> null
            }
        }
    }
}
