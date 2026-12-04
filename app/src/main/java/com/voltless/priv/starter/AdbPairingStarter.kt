package com.voltless.priv.starter

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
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
 * IMPORTANT — library API not verified in this environment: the actual wire protocol (TLS pairing
 * handshake, adb auth challenge/signing, stream framing) is NOT reimplemented here by hand; that
 * would be a large, security-sensitive undertaking in its own right. This class is written
 * against the public API shape of `io.github.muntashirakon:libadb-android` (an actively
 * maintained libadb fork; see the dependency added in app/build.gradle.kts), specifically its
 * `AdbPairingClient` and `AdbConnectionManager`/`AdbStream` classes. I could not reach the
 * library's docs or Javadoc to confirm exact method and constructor names/signatures from this
 * sandbox, so every call into that library below is marked "CHECK:" — please confirm each one
 * against the version you pin before relying on this path, most easily by opening the library's
 * sources in Android Studio and letting autocomplete/compiler errors guide small renames. The
 * surrounding structure (discovery, notification, key storage, command string) should not need to
 * change.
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
            val keyPair = PrivKeyStore.load(context) ?: PrivKeyStore.generateAndStore(context)
            val paired = pair(pairingTarget, code, keyPair)
            if (!paired) return fail("Pairing was rejected. Check the code and try again.")

            val connectTarget = discover(SERVICE_TYPE_CONNECT).also { onStep?.invoke(Step.DiscoveringConnectService) }
            onStep?.invoke(Step.Connecting)
            val session = connect(connectTarget, keyPair) ?: return fail("Could not open an adb shell session.")

            onStep?.invoke(Step.StartingServer)
            val apkPath = context.applicationInfo.sourceDir
            val applicationId = context.packageName
            val mainClass = "com.voltless.priv.server.PrivServerMain"
            val command = "nohup app_process -Djava.class.path=$apkPath /system/bin " +
                "--nice-name=voltless_priv $mainClass $applicationId $token > /dev/null 2>&1 &"
            val ran = session.runShellCommand(command) // CHECK: method name/signature on AdbStream/AdbConnection
            session.close()

            if (!ran) return fail("The device accepted the connection but the server command failed to run.")
            onStep?.invoke(Step.Done)
            true
        } catch (e: Throwable) {
            fail(e.message ?: e.javaClass.simpleName)
        }
    }

    /** Reconnect using a previously stored key — no pairing code needed, just like adb normally works. */
    suspend fun reconnect(token: String): Boolean {
        val keyPair = PrivKeyStore.load(context) ?: return false
        return try {
            val connectTarget = discover(SERVICE_TYPE_CONNECT).also { onStep?.invoke(Step.DiscoveringConnectService) }
            onStep?.invoke(Step.Connecting)
            val session = connect(connectTarget, keyPair) ?: return false
            onStep?.invoke(Step.StartingServer)
            val apkPath = context.applicationInfo.sourceDir
            val applicationId = context.packageName
            val mainClass = "com.voltless.priv.server.PrivServerMain"
            val command = "nohup app_process -Djava.class.path=$apkPath /system/bin " +
                "--nice-name=voltless_priv $mainClass $applicationId $token > /dev/null 2>&1 &"
            val ran = session.runShellCommand(command)
            session.close()
            if (ran) onStep?.invoke(Step.Done)
            ran
        } catch (e: Throwable) {
            fail(e.message ?: e.javaClass.simpleName); false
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

    // ---- pairing + connect (adb wire protocol) — see class doc: verify against the pinned library ----

    private fun pair(target: DiscoveredService, code: String, keyPair: java.security.KeyPair): Boolean {
        // CHECK: constructor/args and method name against io.github.muntashirakon:libadb-android.
        // Expected shape, approximately:
        //   val client = AdbPairingClient(target.host.hostAddress, target.port, code, keyPair)
        //   return client.start() // returns boolean or throws
        throw NotImplementedError(
            "Wire up AdbPairingClient from the pinned libadb-android version here; see the " +
                "CHECK comments above start() and the class doc for what's expected."
        )
    }

    private fun connect(target: DiscoveredService, keyPair: java.security.KeyPair): AdbShellSession? {
        // CHECK: against AdbConnectionManager / AdbConnection / AdbStream in the pinned library.
        // Expected shape, approximately:
        //   val connection = AdbConnectionManager.getInstance(context).also { it.setKeyPair(keyPair) }
        //   val stream = connection.connect(target.host.hostAddress, target.port).openShell()
        //   return AdbShellSession(stream)
        throw NotImplementedError(
            "Wire up AdbConnectionManager from the pinned libadb-android version here; see the " +
                "CHECK comments above connect() and the class doc for what's expected."
        )
    }

    /** Thin wrapper so the rest of this class doesn't depend on the library's exact stream type. */
    private class AdbShellSession(private val underlying: Any) {
        fun runShellCommand(command: String): Boolean {
            // CHECK: replace with e.g. (underlying as AdbStream).write((command + "\n").toByteArray())
            throw NotImplementedError("Implement command execution over the library's shell stream type.")
        }
        fun close() {
            // CHECK: replace with the library's stream/connection close call.
        }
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
        val filter = Intent(ACTION_PAIRING_CODE_ENTERED)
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
        private const val SERVICE_TYPE_PAIRING = "_adb-tls-pairing._tcp"
        private const val SERVICE_TYPE_CONNECT = "_adb-tls-connect._tcp"
        private const val CHANNEL_ID = "voltless_priv_setup"
        private const val NOTIFICATION_ID = 7421
        private const val ACTION_PAIRING_CODE_ENTERED = "com.voltless.priv.ACTION_PAIRING_CODE_ENTERED"
        private const val KEY_PAIRING_CODE = "pairing_code"
    }
}
