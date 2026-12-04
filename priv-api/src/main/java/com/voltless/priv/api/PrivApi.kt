package com.voltless.priv.api

import android.content.ContentResolver
import android.content.Context
import android.os.Bundle
import com.voltless.priv.IPrivService

sealed class PrivAccessResult {
    data class Granted(val service: IPrivService, val scope: String) : PrivAccessResult()
    object Denied : PrivAccessResult()
    /** Voltless is installed but hasn't completed its own "Setup privilege" step yet. */
    object HostNotReady : PrivAccessResult()
    object HostNotInstalled : PrivAccessResult()
}

/**
 * Drop-in client for any app that wants to use Voltless's privileged server. This is a small,
 * synchronous call to Voltless's own ContentProvider — not Shizuku's wire protocol — so it only
 * works against Voltless (or another app embedding the same `com.voltless.priv` provider
 * contract), not against the real Shizuku app. Call requestAccess() off the main thread: the
 * first call for a never-before-seen app blocks while Voltless shows its own consent dialog.
 */
object PrivApi {
    // Current id first; the old one is kept so apps built against older Voltless still resolve.
    private val VOLTLESS_APPLICATION_IDS = listOf("moe.shizuku.privileged.api.voltless", "com.voltless.companion")
    private const val METHOD = "requestAccess"

    fun requestAccess(context: Context): PrivAccessResult {
        val resolver: ContentResolver = context.contentResolver
        var found: Bundle? = null
        for (id in VOLTLESS_APPLICATION_IDS) {
            found = try { resolver.call("$id.priv", METHOD, null, null) } catch (e: Exception) { null }
            if (found != null) break
        }
        val result: Bundle = found ?: return PrivAccessResult.HostNotInstalled

        return when (result.getString("status")) {
            "granted" -> {
                val binder = result.getBinder("binder") ?: return PrivAccessResult.Denied
                val service = IPrivService.Stub.asInterface(binder)
                PrivAccessResult.Granted(service, result.getString("scope") ?: "read_only")
            }
            "not_ready" -> PrivAccessResult.HostNotReady
            else -> PrivAccessResult.Denied
        }
    }
}
