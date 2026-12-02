package com.voltless.companion.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

/** Runs blocking [block] on IO; if the coroutine is cancelled, [onCancel] runs (e.g. closes the socket) to unblock it. */
suspend fun <T> ioCancellable(onCancel: () -> Unit, block: () -> T): T = coroutineScope {
    val work = async(Dispatchers.IO) { block() }
    try {
        work.await()
    } catch (e: CancellationException) {
        runCatching(onCancel)
        throw e
    }
}

/** Error whose message is safe to show to the user as-is. */
class UserError(message: String) : Exception(message)

fun humanSize(bytes: Long): String {
    if (bytes < 0) return "unknown size"
    val units = arrayOf("B", "KB", "MB", "GB", "TB")
    var v = bytes.toDouble(); var u = 0
    while (v >= 1024 && u < units.lastIndex) { v /= 1024; u++ }
    return if (u == 0) "$bytes B" else "%.1f %s".format(v, units[u])
}

/** Reduce an untrusted file name from the peer to a single safe path component. */
fun sanitizeFileName(raw: String): String? {
    var n = raw.substringAfterLast('/').substringAfterLast('\\').trim()
    n = n.filter { !it.isISOControl() }.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim()
    if (n.isEmpty() || n == "." || n == "..") return null
    while (n.toByteArray().size > 200) n = n.dropLast(1)
    return n
}
