package com.voltless.companion.clipboard

import android.app.Activity
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import com.voltless.companion.core.Core
import com.voltless.companion.core.Perms

/**
 * Invisible activity behind the "Send clipboard" notification button and the automatic background reader. Android only
 * lets an app read the clipboard while it has window focus, so this appears for a split second, reads the clipboard,
 * hands it to [ClipManager] and finishes. The outcome is shown as a toast (button) or quietly (automatic).
 */
class ClipboardSendActivity : Activity() {
    private var handled = false
    private val handler = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        overridePendingTransition(0, 0)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || handled) return
        handled = true
        if (intent?.getBooleanExtra(EXTRA_AUTO, false) == true) {
            // Started by a clipboard change in the background: quiet, same rules as automatic sync. The system can
            // take a few milliseconds to register our focus, so a refused read is retried briefly before giving up.
            if (Perms.bluetoothGranted(this)) autoRead(0) else close()
            return
        }
        if (!Perms.bluetoothGranted(this)) {
            android.widget.Toast.makeText(this, "Open Voltless and grant the Bluetooth permission first.", android.widget.Toast.LENGTH_LONG).show()
        } else {
            Core.clip.sendCurrentClipboard(this, toast = true)
        }
        close()
    }

    private fun autoRead(attempt: Int) {
        if (isFinishing || isDestroyed) return
        val done = Core.clip.onAppFocused(this)
        if (done || attempt >= MAX_ATTEMPTS) close() else handler.postDelayed({ autoRead(attempt + 1) }, RETRY_MS)
    }

    private fun close() {
        handler.removeCallbacksAndMessages(null)
        if (!isFinishing) finish()
        overridePendingTransition(0, 0)
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    companion object {
        /** Set when the activity was started automatically by a clipboard change rather than by the user. */
        const val EXTRA_AUTO = "auto"
        private const val MAX_ATTEMPTS = 8
        private const val RETRY_MS = 120L
    }
}
