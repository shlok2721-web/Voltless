package com.voltless.companion.core

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.Context
import com.voltless.companion.hotspot.ShizukuBridge
import kotlinx.coroutines.delay

/**
 * Turns Bluetooth on without user interaction where Android allows it. Since Android 10/13 apps cannot toggle
 * the radio themselves, so the order is: the public API (works on old targets), then Shizuku's shell
 * (`svc bluetooth enable`). Returns whether the radio ended up on; callers carry on either way.
 */
object Radios {
    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    suspend fun ensureBluetooth(ctx: Context, waitMs: Long = 4_000): Boolean {
        val adapter = ctx.getSystemService(BluetoothManager::class.java)?.adapter ?: return false
        if (adapter.isEnabled) return true
        runCatching { adapter.enable() }
        if (!waitFor(waitMs / 2) { adapter.isEnabled } && ShizukuBridge.isReady()) {
            ShizukuBridge.call(ctx) { it.exec("svc bluetooth enable") }
        }
        return waitFor(waitMs) { adapter.isEnabled }
    }

    private suspend fun waitFor(ms: Long, cond: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) { if (cond()) return true; delay(250) }
        return cond()
    }
}
