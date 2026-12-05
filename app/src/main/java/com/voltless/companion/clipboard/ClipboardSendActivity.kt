package com.voltless.companion.clipboard

import android.app.Activity
import android.os.Bundle
import com.voltless.companion.core.Core
import com.voltless.companion.core.Perms

/**
 * Invisible activity behind the "Send clipboard" notification button. Android only lets an app read the clipboard
 * while it has window focus, so this appears for a split second, reads the clipboard, hands it to [ClipManager] and
 * finishes. The outcome is shown as a toast.
 */
class ClipboardSendActivity : Activity() {
    private var handled = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        overridePendingTransition(0, 0)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || handled) return
        handled = true
        if (intent?.getBooleanExtra(EXTRA_AUTO, false) == true) {
            // Started by a clipboard change in the background: quiet, same rules as automatic sync.
            if (Perms.bluetoothGranted(this)) Core.clip.onAppFocused(this)
        } else if (!Perms.bluetoothGranted(this)) {
            android.widget.Toast.makeText(this, "Open Voltless and grant the Bluetooth permission first.", android.widget.Toast.LENGTH_LONG).show()
        } else {
            Core.clip.sendCurrentClipboard(this, toast = true)
        }
        finish()
        overridePendingTransition(0, 0)
    }

    companion object {
        /** Set when the activity was started automatically by a clipboard change rather than by the user. */
        const val EXTRA_AUTO = "auto"
    }
}
