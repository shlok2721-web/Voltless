package com.voltless.priv.starter

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import androidx.core.app.RemoteInput
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import io.github.muntashirakon.adb.AdbStream
import kotlinx.coroutines.suspendCancellableCoroutine
import java.net.InetAddress
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Drives the Android 11+ "wireless debugging" pairing flow end to end: discovers the pairing and
 * connect mDNS services Developer Options advertises, asks the user for the 6-digit pairing code
 * via a notification text field, pairs, connects, and runs the same app_process command
 * RootStarter uses — all over the adb protocol instead of `su`.
 *
 * The wire protocol itself (TLS pairing handshake, adb auth challenge/signing, stream framing) is
 * not reimplemented here by hand — that would be a large, security-sensitive undertaking in its
 * own right — but delegated to `com.github.MuntashirAkon:libadb-android:1.0.1` (via JitPack; see
 * settings.gradle.kts / app/build.gradle.kts), used the way its own README and issue tracker
 * document: a concrete `AbsAdbConnectionManager` (see VoltlessAdbConnectionManager) exposes
 * `pair(host, port, pairingCode)`, `connect(host, port)` and `openStream("shell:")`, the last
 * returning an `AdbStream` you read/write via `openInputStream()`/`openOutputStream()`. The
 * `io.github.muntashirakon.adb` package name and `AdbStream` import above are the one piece I
 * could not double-check against the exact 1.0.1 tag's source layout — if that import doesn't
 * resolve, Android Studio's "add import" on `AdbStream`/`AbsAdbConnectionManager` will find the
 * right package in two clicks.
 */
class AdbPairingStarter(private val context: Context) {

    sealed class Step {
        object DiscoveringPairingService : Step()
        object WaitingForPairingCode : Step()
        object Pairing : Step()
        object DiscoveringConnectService : Step()
        object Connecting : Step()
        object StartingServer : Step()
        data class Failed(val message: String) : Step()
        object Done : Step()
    }

    var onStep: ((Step) -> Unit)? = null

    private val nsd by lazy { context.getSystemService(Context.NSD_SERVICE) as NsdManager }

    /** Entry point. Call from a background coroutine; suspends across the whole flow. */
    suspend fun start(token: String): Boolean {
        return try {
            val pairingTarget = discover(SERVICE_TYPE_PAIRING).also { onStep?.invoke(Step.DiscoveringPairingService) }
            onStep?.invoke(Step.WaitingForPairingCode)
            val code = awaitPairingCodeFromNotification()
                ?: return fail("No pairing code entered.")

            onStep?.invoke(Step.Pairing)
            // A fresh identity each first-time pairing is simplest and matches how adb normally
            // behaves (a new key per "adb pair"); PrivKeyStore.load() is still what every later
            // reconnect() uses, so this identity is what gets re-used until the user re-pairs.
            val identity = PrivKeyStore.generateAndStore(context)
            VoltlessAdbConnectionManager.reset()
            val manager = VoltlessAdbConnectionManager.getInstance(identity)

            Log.w(TAG, "pairing with ${pairingTarget.host.hostAddress}:${pairingTarget.port}")
            val paired = manager.pair(pairingTarget.host.hostAddress, pairingTarget.port, code)
            if (!paired) return fail("Pairing was rejected. Check the code and try again.")

            val connectTarget = discover(SERVICE_TYPE_CONNECT).also { onStep?.invoke(Step.DiscoveringConnectService) }
            onStep?.invoke(Step.Connecting)
            Log.w(TAG, "connecting to ${connectTarget.host.hostAddress}:${connectTarget.port}")
            if (!manager.connect(connectTarget.host.hostAddress, connectTarget.port)) {
                return fail("Paired, but connecting to the device's adb daemon failed.")
            }

            onStep?.invoke(Step.StartingServer)
            val ran = runServerCommand(manager, token)
            if (!ran) return fail("The device accepted the connection but the server command failed to run.")
            onStep?.invoke(Step.Done)
            true
        } catch (e: Throwable) {
            Log.e(TAG, "start() failed", e)
            fail(e.message ?: e.javaClass.simpleName)
        }
    }

    /** Reconnect using a previously stored identity — no pairing code needed, just like adb normally works. */
    suspend fun reconnect(token: String): Boolean {
        val identity = PrivKeyStore.load(context) ?: return false
        return try {
            val manager = VoltlessAdbConnectionManager.getInstance(identity)
            val connectTarget = discover(SERVICE_TYPE_CONNECT).also { onStep?.invoke(Step.DiscoveringConnectService) }
            onStep?.invoke(Step.Connecting)
            Log.w(TAG, "reconnecting to ${connectTarget.host.hostAddress}:${connectTarget.port}")
            if (!manager.connect(connectTarget.host.hostAddress, connectTarget.port)) {
                return fail("Could not connect to the device's adb daemon. Re-pair if this keeps happening.")
            }

            onStep?.invoke(Step.StartingServer)
            val ran = runServerCommand(manager, token)
            if (ran) onStep?.invoke(Step.Done)
            ran
        } catch (e: Throwable) {
            Log.e(TAG, "reconnect() failed", e)
            fail(e.message ?: e.javaClass.simpleName); false
        }
    }

    private fun runServerCommand(manager: VoltlessAdbConnectionManager, token: String): Boolean {
        val apkPath = context.applicationInfo.sourceDir
        val applicationId = context.packageName
        val mainClass = "com.voltless.priv.server.PrivServerMain"
        // setsid + nohup + & so the server survives this adb shell closing; output goes to a file in
        // /data/local/tmp (writable by shell) so a crash on startup can be inspected afterwards.
        val command = "setsid nohup app_process -Djava.class.path=$apkPath /system/bin " +
            "--nice-name=voltless_priv $mainClass $applicationId $token " +
            "> /data/local/tmp/voltless_priv.log 2>&1 &"
        return try {
            val stream: AdbStream = manager.openStream("shell:$command")
            // Drain until the shell exits (immediately, since the command is backgrounded). Closing
            // the stream straight after opening can tear the shell down before it forks the server.
            val input = stream.openInputStream()
            val buf = ByteArray(1024)
            val deadline = System.currentTimeMillis() + 5_000
            while (System.currentTimeMillis() < deadline) {
                val n = input.read(buf)
                if (n < 0) break
                Log.w(TAG, "shell output: " + String(buf, 0, n))
            }
            runCatching { stream.close() }
            true
        } catch (e: Throwable) {
            Log.e(TAG, "runServerCommand failed", e)
            false
        }
    }

    private fun fail(message: String): Boolean {
        onStep?.invoke(Step.Failed(message))
        return false
    }

    // ---- mDNS discovery of the services Developer Options -> Wireless debugging advertises ----

    private data class DiscoveredService(val host: InetAddress, val port: Int)

    private suspend fun discover(serviceType: String): DiscoveredService =
        suspendCancellableCoroutine { cont ->
            lateinit var listener: NsdManager.DiscoveryListener
            listener = object : NsdManager.DiscoveryListener {
                override fun onDiscoveryStarted(regType: String) {}
                override fun onServiceFound(service: NsdServiceInfo) {
                    nsd.resolveService(service, object : NsdManager.ResolveListener {
                        override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {}
                        override fun onServiceResolved(info: NsdServiceInfo) {
                            runCatching { nsd.stopServiceDiscovery(listener) }
                            if (cont.isActive) cont.resume(DiscoveredService(info.host, info.port))
                        }
                    })
                }
                override fun onServiceLost(service: NsdServiceInfo) {}
                override fun onDiscoveryStopped(serviceType: String) {}
                override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                    if (cont.isActive) cont.resumeWithException(IllegalStateException("Discovery failed to start ($errorCode). Is the phone on Wi-Fi with Wireless debugging on?"))
                }
                override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
            }
            nsd.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, listener)
            cont.invokeOnCancellation { runCatching { nsd.stopServiceDiscovery(listener) } }
        }

    // ---- pairing-code entry via a notification RemoteInput, since there is no foreground UI here ----

    private suspend fun awaitPairingCodeFromNotification(): String? = suspendCancellableCoroutine { cont ->
        val nm = context.getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Privilege setup", NotificationManager.IMPORTANCE_HIGH)
            )
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                val code = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(KEY_PAIRING_CODE)?.toString()
                context.unregisterReceiver(this)
                nm.cancel(NOTIFICATION_ID)
                if (cont.isActive) cont.resume(code?.trim())
            }
        }
        if (Build.VERSION.SDK_INT >= 33) {
            context.registerReceiver(receiver, android.content.IntentFilter(ACTION_PAIRING_CODE_ENTERED), Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            context.registerReceiver(receiver, android.content.IntentFilter(ACTION_PAIRING_CODE_ENTERED))
        }

        val remoteInput = RemoteInput.Builder(KEY_PAIRING_CODE)
            .setLabel("6-digit pairing code")
            .build()
        val replyIntent = Intent(ACTION_PAIRING_CODE_ENTERED).setPackage(context.packageName)
        val replyPendingIntent = PendingIntent.getBroadcast(
            context, 0, replyIntent,
            PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val action = NotificationCompat.Action.Builder(0, "Enter code", replyPendingIntent)
            .addRemoteInput(remoteInput)
            .build()
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Pair Voltless with this device")
            .setContentText("Open Developer options > Wireless debugging > Pair device with pairing code, then enter it here.")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .addAction(action)
            .setAutoCancel(true)
            .build()
        nm.notify(NOTIFICATION_ID, notification)

        cont.invokeOnCancellation {
            runCatching { context.unregisterReceiver(receiver) }
            nm.cancel(NOTIFICATION_ID)
        }
    }

    companion object {
        private const val TAG = "VoltlessAdb"
        private const val SERVICE_TYPE_PAIRING = "_adb-tls-pairing._tcp"
        private const val SERVICE_TYPE_CONNECT = "_adb-tls-connect._tcp"
        private const val CHANNEL_ID = "voltless_priv_setup"
        private const val NOTIFICATION_ID = 7421
        private const val ACTION_PAIRING_CODE_ENTERED = "com.voltless.priv.ACTION_PAIRING_CODE_ENTERED"
        private const val KEY_PAIRING_CODE = "pairing_code"
    }
}
