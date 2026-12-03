package com.voltless.companion.hotspot

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import rikka.shizuku.Shizuku
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

enum class ShizukuStatus { NOT_RUNNING, NEEDS_PERMISSION, READY }

/** Binds the Shizuku UserService on demand, exactly like ShizukuExecutor in ConnectTimer. */
object ShizukuBridge {
    val status = MutableStateFlow(ShizukuStatus.NOT_RUNNING)

    fun init() {
        runCatching {
            Shizuku.addBinderReceivedListenerSticky { refresh() }
            Shizuku.addBinderDeadListener { refresh() }
            Shizuku.addRequestPermissionResultListener { _, _ -> refresh() }
        }
        refresh()
    }

    fun refresh() {
        status.value = try {
            if (!Shizuku.pingBinder()) ShizukuStatus.NOT_RUNNING
            else if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) ShizukuStatus.READY
            else ShizukuStatus.NEEDS_PERMISSION
        } catch (_: Throwable) { ShizukuStatus.NOT_RUNNING }
    }

    fun requestPermission() { runCatching { Shizuku.requestPermission(4711) } }

    fun isReady(): Boolean { refresh(); return status.value == ShizukuStatus.READY }

    /** Runs [block] against the shell-UID service. Returns "FAILED: ..." strings instead of throwing. */
    suspend fun call(ctx: Context, block: (ICommandService) -> String): String {
        if (!isReadyQuiet()) return "FAILED: Shizuku is not running or Voltless is not authorised in Shizuku."
        val app = ctx.applicationContext
        return suspendCancellableCoroutine { cont ->
            val args = Shizuku.UserServiceArgs(ComponentName(app, ShellUserService::class.java))
                .daemon(false)
                .processNameSuffix("voltless")
                .tag("voltless-shell-service")
                .version(2)
            val finished = AtomicBoolean(false)
            lateinit var connection: ServiceConnection

            fun finish(message: String) {
                if (!finished.compareAndSet(false, true)) return
                runCatching { Shizuku.unbindUserService(args, connection, false) }
                if (cont.isActive) cont.resume(message)
            }

            connection = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                    val service = ICommandService.Stub.asInterface(binder)
                    CoroutineScope(Dispatchers.IO).launch {
                        val r = try { block(service) } catch (e: Exception) {
                            "FAILED: Shizuku service call: ${e.message ?: e.javaClass.simpleName}"
                        }
                        finish(r)
                    }
                }
                override fun onServiceDisconnected(name: ComponentName?) {
                    finish("FAILED: Shizuku service disconnected before the operation completed.")
                }
            }
            cont.invokeOnCancellation { runCatching { Shizuku.unbindUserService(args, connection, false) } }
            try {
                Shizuku.bindUserService(args, connection)
            } catch (e: Exception) {
                finish("FAILED: Could not bind Shizuku service: ${e.message ?: e.javaClass.simpleName}")
            }
        }
    }

    private fun isReadyQuiet() = try {
        Shizuku.pingBinder() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    } catch (_: Throwable) { false }
}
