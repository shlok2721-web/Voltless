package com.voltless.priv

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Apps that have asked for privileged access and are waiting for the user's answer. Persisted so a
 * request is still listed (and can be authorized) after the requesting app's call has timed out,
 * after Voltless was killed, or when the consent popup could not be shown because Voltless was in
 * the background. PrivSetupActivity renders this list with Allow / Deny buttons.
 */
object PendingRequests {
    data class Request(val packageName: String, val timeMs: Long)

    private const val PREFS = "voltless_priv_pending"
    private const val PREFIX = "req:"

    private val _requests = MutableStateFlow<List<Request>>(emptyList())
    val requests: StateFlow<List<Request>> = _requests

    private fun Context.prefs() = getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun refresh(context: Context) {
        _requests.value = context.prefs().all
            .filterKeys { it.startsWith(PREFIX) }
            .mapNotNull { (k, v) -> (v as? Long)?.let { Request(k.removePrefix(PREFIX), it) } }
            .sortedByDescending { it.timeMs }
    }

    /** Returns true if this package was not already pending (so callers can notify only once). */
    fun add(context: Context, packageName: String): Boolean {
        val isNew = !context.prefs().contains(PREFIX + packageName)
        context.prefs().edit().putLong(PREFIX + packageName, System.currentTimeMillis()).apply()
        refresh(context)
        return isNew
    }

    fun remove(context: Context, packageName: String) {
        context.prefs().edit().remove(PREFIX + packageName).apply()
        refresh(context)
    }

    fun contains(context: Context, packageName: String): Boolean =
        context.prefs().contains(PREFIX + packageName)
}
