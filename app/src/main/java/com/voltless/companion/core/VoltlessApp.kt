package com.voltless.companion.core

import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.voltless.companion.bluetooth.BtManager
import com.voltless.companion.clipboard.ClipManager
import com.voltless.companion.hotspot.HotspotManager
import com.voltless.companion.hotspot.ShizukuBridge
import com.voltless.companion.wifi.WifiControlManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/** Process-wide singletons. Kept deliberately small: one app, one registered laptop. */
object Core {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    lateinit var prefs: Prefs
    lateinit var notifier: Notifier
    lateinit var bt: BtManager
    lateinit var wifi: WifiControlManager
    lateinit var hotspot: HotspotManager
    lateinit var engine: TransferEngine
    lateinit var clip: ClipManager
    private var ready = false

    fun init(app: Application) {
        if (ready) return
        ready = true
        prefs = Prefs(app)
        notifier = Notifier(app)
        bt = BtManager(app, prefs, scope)
        wifi = WifiControlManager(app, prefs, scope)
        hotspot = HotspotManager(app, prefs, scope)
        engine = TransferEngine(app, prefs, bt, wifi, hotspot, notifier, scope)
        clip = ClipManager(app, prefs, bt, scope)
        // Clipboard syncs wait while a file transfer owns the radios, so the two never compete for Bluetooth/Wi-Fi.
        clip.transferBusy = { engine.busy.value }
        bt.onIncoming = { engine.handleIncoming(it) }
        wifi.onIncoming = { engine.handleIncoming(it) }
        ShizukuBridge.init(app)
    }

    fun startService(ctx: Context) {
        ContextCompat.startForegroundService(ctx, Intent(ctx, TransferService::class.java).setAction(TransferService.ACTION_START))
    }
}

class VoltlessApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Core.init(this)
    }
}

object Perms {
    fun required(): List<String> = buildList {
        if (Build.VERSION.SDK_INT >= 31) add(android.Manifest.permission.BLUETOOTH_CONNECT)
        if (Build.VERSION.SDK_INT >= 33) {
            add(android.Manifest.permission.POST_NOTIFICATIONS)
            add(android.Manifest.permission.NEARBY_WIFI_DEVICES)
        } else add(android.Manifest.permission.ACCESS_FINE_LOCATION)
    }

    fun missing(ctx: Context) = required().filter { ctx.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }

    fun bluetoothGranted(ctx: Context) = Build.VERSION.SDK_INT < 31 ||
        ctx.checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
}
