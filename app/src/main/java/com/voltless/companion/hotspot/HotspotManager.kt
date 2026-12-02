package com.voltless.companion.hotspot

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.voltless.companion.core.HotspotMethod
import com.voltless.companion.core.Net
import com.voltless.companion.core.Prefs
import com.voltless.companion.core.UserError
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class HotspotState(val active: Boolean = false, val ip: String? = null)

/**
 * Starts/stops the Android hotspot for a transfer and reads its real SSID, passphrase and IP at runtime.
 *  - Shizuku (default): same TetheringManager/ITetheringConnector path as the ConnectTimer project.
 *  - Local-only (fallback, no Shizuku): WifiManager.startLocalOnlyHotspot(), reservation kept for the whole transfer.
 * A hotspot that was already running is reused and never stopped by us.
 */
class HotspotManager(private val ctx: Context, private val prefs: Prefs, @Suppress("unused") private val scope: CoroutineScope) {
    data class Access(val ssid: String, val password: String, val ip: String)
    enum class Used { SHIZUKU, LOCAL_ONLY }
    class Lease(val access: Access, val startedByUs: Boolean, val used: Used?)

    val state = MutableStateFlow(HotspotState())
    private val mutex = Mutex()
    private var reservation: WifiManager.LocalOnlyHotspotReservation? = null

    fun refresh() {
        val ip = Net.hotspotAddress(ctx)?.hostAddress
        state.value = HotspotState(ip != null, ip)
    }

    private fun hasLocalOnlyPermission(): Boolean =
        if (Build.VERSION.SDK_INT >= 33)
            ctx.checkSelfPermission(android.Manifest.permission.NEARBY_WIFI_DEVICES) == PackageManager.PERMISSION_GRANTED
        else ctx.checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    suspend fun ensureActive(): Lease = mutex.withLock {
        val existing = Net.hotspotAddress(ctx)?.hostAddress
        if (existing != null) {
            val ours = reservation != null
            val creds = credentialsFromShizukuOrManual()
                ?: reservationCreds()
                ?: throw UserError("The hotspot is already on, but its name and password can't be read. Enter them under Settings > Hotspot, or start Shizuku.")
            refresh()
            return@withLock Lease(Access(creds.first, creds.second, existing), startedByUs = ours, used = if (ours) Used.LOCAL_ONLY else null)
        }

        val method = prefs.hotspotMethod.value
        val shizuku = ShizukuBridge.isReady()
        val use = when (method) {
            HotspotMethod.SHIZUKU -> if (shizuku) Used.SHIZUKU else throw UserError("Shizuku is not running or Voltless is not authorised. Start Shizuku or choose another hotspot method in Settings.")
            HotspotMethod.LOCAL_ONLY -> Used.LOCAL_ONLY
            HotspotMethod.AUTO -> if (shizuku) Used.SHIZUKU else Used.LOCAL_ONLY
        }

        var creds: Pair<String, String>?
        when (use) {
            Used.SHIZUKU -> {
                val r = ShizukuBridge.call(ctx) { it.setHotspot(true) }
                if (!r.startsWith("OK")) throw UserError(r.removePrefix("FAILED: ").take(300))
                val ip = awaitIp(20_000) ?: run { stopShizuku(); throw UserError("The hotspot started but no usable network address appeared.") }
                creds = credentialsFromShizukuOrManual()
                if (creds == null) { stopShizuku(); throw UserError("The hotspot started but its name and password can't be read. Enter them under Settings > Hotspot.") }
                refresh()
                Lease(Access(creds.first, creds.second, ip), true, Used.SHIZUKU)
            }
            Used.LOCAL_ONLY -> {
                if (!hasLocalOnlyPermission()) throw UserError("Allow the 'Nearby devices' / location permission to use the local-only hotspot.")
                startLocalOnly()
                val ip = awaitIp(20_000) ?: run { closeLocalOnly(); throw UserError("The local-only hotspot started but no usable network address appeared.") }
                creds = reservationCreds()
                if (creds == null) { closeLocalOnly(); throw UserError("This phone did not report the local-only hotspot's credentials.") }
                refresh()
                Lease(Access(creds.first, creds.second, ip), true, Used.LOCAL_ONLY)
            }
        }
    }

    /** Stops the hotspot only if [lease] says we started it. Safe to call from a cancelled coroutine. */
    suspend fun release(lease: Lease?) {
        if (lease == null || !lease.startedByUs) return
        withContext(NonCancellable) {
            when (lease.used) {
                Used.SHIZUKU -> stopShizuku()
                Used.LOCAL_ONLY -> closeLocalOnly()
                null -> {}
            }
            delay(300)
            refresh()
        }
    }

    /** Manual escape hatch from Settings. */
    suspend fun forceOff(): String = withContext(NonCancellable) {
        closeLocalOnly()
        val r = if (ShizukuBridge.isReady()) ShizukuBridge.call(ctx) { it.setHotspot(false) } else "FAILED: Shizuku not available."
        delay(300); refresh()
        r
    }

    private suspend fun stopShizuku() { ShizukuBridge.call(ctx) { it.setHotspot(false) } }

    private suspend fun awaitIp(timeoutMs: Long): String? {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            Net.hotspotAddress(ctx)?.hostAddress?.let { return it }
            delay(500)
        }
        return null
    }

    private suspend fun credentialsFromShizukuOrManual(): Pair<String, String>? {
        val ms = prefs.manualSsid.value.trim()
        if (ms.isNotEmpty()) return ms to prefs.manualPass.value
        if (!ShizukuBridge.isReady()) return null
        val r = ShizukuBridge.call(ctx) { it.getHotspotConfig() }
        if (r.startsWith("FAILED")) return null
        return try {
            val j = JSONObject(r)
            j.getString("ssid") to j.optString("password", "")
        } catch (_: Exception) { null }
    }

    // ---- local-only hotspot (WifiManager.startLocalOnlyHotspot) ----

    @SuppressLint("MissingPermission")
    private suspend fun startLocalOnly() {
        val wm = ctx.getSystemService(WifiManager::class.java)
        suspendCancellableCoroutine { cont ->
            try {
                wm.startLocalOnlyHotspot(object : WifiManager.LocalOnlyHotspotCallback() {
                    override fun onStarted(r: WifiManager.LocalOnlyHotspotReservation) {
                        reservation = r
                        if (cont.isActive) cont.resume(Unit) else r.close()
                    }
                    override fun onStopped() { reservation = null; refresh() }
                    override fun onFailed(reason: Int) {
                        val why = when (reason) {
                            ERROR_NO_CHANNEL -> "no Wi-Fi channel available"
                            ERROR_INCOMPATIBLE_MODE -> "Wi-Fi is in an incompatible mode (is the normal hotspot or Wi-Fi Direct on?)"
                            ERROR_TETHERING_DISALLOWED -> "tethering is disallowed on this device or by policy"
                            else -> "error $reason (location services may need to be on, or the manufacturer blocks it)"
                        }
                        if (cont.isActive) cont.resumeWithException(UserError("Local-only hotspot failed: $why."))
                    }
                }, Handler(Looper.getMainLooper()))
            } catch (e: SecurityException) {
                cont.resumeWithException(UserError("Permission denied while starting the local-only hotspot."))
            } catch (e: IllegalStateException) {
                cont.resumeWithException(UserError("Local-only hotspot unavailable right now: ${e.message}"))
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun reservationCreds(): Pair<String, String>? {
        val r = reservation ?: return null
        return if (Build.VERSION.SDK_INT >= 30) {
            val c = r.softApConfiguration
            val ssid = c.ssid ?: return null
            ssid to (c.passphrase ?: "")
        } else {
            val c = r.wifiConfiguration ?: return null
            (c.SSID?.trim('"') ?: return null) to (c.preSharedKey?.trim('"') ?: "")
        }
    }

    private fun closeLocalOnly() {
        runCatching { reservation?.close() }
        reservation = null
    }
}
