package com.voltless.priv.starter

import android.content.Context
import com.voltless.priv.PrivHost
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

enum class PrivMethod { ROOT, WIRELESS_ADB, NONE }

sealed class SetupResult {
    data class Success(val method: PrivMethod) : SetupResult()
    data class Failure(val message: String) : SetupResult()
    /** Wireless debugging is off or the phone isn't on Wi-Fi; caller should deep-link to settings. */
    object NeedsWirelessDebugging : SetupResult()
}

/**
 * The "Setup privilege" button's logic: root if available, otherwise wireless adb (pairing the
 * first time, a plain reconnect on every run after that since the key is already stored).
 */
object PrivStarter {
    private const val PREFS = "voltless_priv_setup"
    private const val KEY_LAST_METHOD = "last_method"

    fun lastMethod(context: Context): PrivMethod =
        PrivMethod.entries.firstOrNull { it.name == context.prefs().getString(KEY_LAST_METHOD, null) } ?: PrivMethod.NONE

    private fun Context.prefs() = getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Call from a coroutine (e.g. an Activity's lifecycleScope). Drives notifications itself. */
    suspend fun setup(context: Context, wirelessDebuggingReady: Boolean): SetupResult {
        val token = UUID.randomUUID().toString()
        PrivHost.currentToken = token

        if (RootStarter.isRootAvailable()) {
            RootStarter.start(context, token)
            val attached = awaitAttach()
            return if (attached) {
                context.prefs().edit().putString(KEY_LAST_METHOD, PrivMethod.ROOT.name).apply()
                SetupResult.Success(PrivMethod.ROOT)
            } else {
                SetupResult.Failure("`su` accepted the command but the server never checked in. Check that your root manager allows background shell processes for Voltless.")
            }
        }

        if (!wirelessDebuggingReady) return SetupResult.NeedsWirelessDebugging

        val starter = AdbPairingStarter(context)
        val hasKey = PrivKeyStore.hasStoredKey(context)
        val ok = if (hasKey) starter.reconnect(token) else starter.start(token)
        if (!ok) return SetupResult.Failure("Could not start the server over wireless debugging. See the notification for details, or try again.")

        val attached = awaitAttach()
        return if (attached) {
            context.prefs().edit().putString(KEY_LAST_METHOD, PrivMethod.WIRELESS_ADB.name).apply()
            SetupResult.Success(PrivMethod.WIRELESS_ADB)
        } else {
            SetupResult.Failure("The adb shell command ran but the server never checked in.")
        }
    }

    /** Re-run after a reboot: root re-elevates silently; wireless adb needs debugging switched on again. */
    suspend fun resumeAfterBoot(context: Context): SetupResult {
        return when (lastMethod(context)) {
            PrivMethod.ROOT -> setup(context, wirelessDebuggingReady = false)
            PrivMethod.WIRELESS_ADB -> setup(context, wirelessDebuggingReady = true)
            PrivMethod.NONE -> SetupResult.Failure("Privilege was never set up on this device.")
        }
    }

    private suspend fun awaitAttach(): Boolean {
        val result = withTimeoutOrNull(12_000L) {
            while (!PrivHost.isAlive()) delay(200)
            true
        }
        return result == true
    }
}
