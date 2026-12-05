package com.voltless.companion.core

import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * Foreground service (type connectedDevice). It exists only to (a) keep the RFCOMM listener alive so the laptop can
 * reach us, and (b) keep a transfer alive in the background. It stops itself when listening is off and nothing is running.
 */
class TransferService : Service() {
    companion object {
        const val ACTION_START = "com.voltless.companion.START"
        const val ACTION_CANCEL = "com.voltless.companion.CANCEL"
        const val ACTION_ACCEPT = "com.voltless.companion.ACCEPT"
        const val ACTION_DECLINE = "com.voltless.companion.DECLINE"
    }

    private var watcher: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        startForeground(
            Notifier.ID_FG,
            Core.notifier.foreground("Voltless", "Starting…", null),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
        )
        if (Core.bt.hasPermission()) {
            Core.bt.startListening()
            Core.clip.startListening() // clipboard sync: its own RFCOMM service, Bluetooth only
        }
        // Wi-Fi control listener + NSD advertisement: needs no registration, so a laptop can find us for first-time pairing.
        if (Core.prefs.listening.value) Core.wifi.startListening()
        watcher = Core.scope.launch {
            combine(
                Core.engine.ui, Core.prefs.listening, Core.bt.listening, Core.prefs.deviceAddress, Core.engine.busy,
                Core.wifi.listening,
            ) { a -> Snapshot(a[0] as TransferUi, a[1] as Boolean, (a[2] as Boolean) || (a[5] as Boolean), a[3] as String?, a[4] as Boolean) }
                .collect { v ->
                    if (v.wantListen && Core.bt.hasPermission()) {
                        Core.bt.startListening()
                        Core.clip.startListening()
                    }
                    if (v.wantListen) Core.wifi.startListening()
                    val text = when {
                        v.ui.active -> "${if (v.ui.sending) "Sending" else "Receiving"} ${v.ui.name}: ${v.ui.detail}"
                        v.wantListen && v.listening -> "Ready to receive from your laptop"
                        v.wantListen -> "Waiting for Wi-Fi or Bluetooth…"
                        else -> "Idle"
                    }
                    runCatching { notifyForeground(text, v.ui) }
                    if (!v.busy && !v.ui.active && !v.wantListen) {
                        Core.bt.stopListening()
                        Core.clip.stopListening()
                        Core.wifi.stopListening()
                        stopSelf()
                    }
                }
        }
    }

    private class Snapshot(val ui: TransferUi, val wantListen: Boolean, val listening: Boolean, val dev: String?, val busy: Boolean)

    private fun notifyForeground(text: String, ui: TransferUi) {
        val n = Core.notifier.foreground("Voltless", text, ui)
        getSystemService(android.app.NotificationManager::class.java).notify(Notifier.ID_FG, n)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CANCEL -> Core.engine.cancel()
            ACTION_ACCEPT -> Core.engine.respondToOffer(true)
            ACTION_DECLINE -> Core.engine.respondToOffer(false)
        }
        return START_STICKY
    }

    override fun onDestroy() {
        watcher?.cancel()
        Core.bt.stopListening()
        Core.clip.stopListening()
        Core.wifi.stopListening()
        super.onDestroy()
    }
}
