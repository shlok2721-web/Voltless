package com.voltless.priv

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class CallLogEntry(val time: Long, val packageName: String, val denied: String?)

/** In-memory ring buffer, newest first, surfaced in Settings > Privileged access > Activity. */
object CallLog {
    private const val MAX = 200
    val entries = MutableStateFlow<List<CallLogEntry>>(emptyList())

    fun record(context: Context, packageName: String, calleeDenied: String?) {
        val entry = CallLogEntry(System.currentTimeMillis(), packageName, calleeDenied)
        entries.value = (listOf(entry) + entries.value).take(MAX)
    }

    fun format(entry: CallLogEntry): String {
        val time = SimpleDateFormat("MMM d, HH:mm:ss", Locale.getDefault()).format(Date(entry.time))
        val status = entry.denied?.let { "denied — $it" } ?: "allowed"
        return "$time  ${entry.packageName}  $status"
    }
}
