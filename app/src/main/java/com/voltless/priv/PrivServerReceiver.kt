package com.voltless.priv

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Declared exported="true" in the manifest because the sender is the shell-uid (2000) server, and
 * the system blocks broadcasts to non-exported receivers from every uid except root/system. The
 * token check below is therefore the real (and only) guard: just a process launched with the
 * current one-shot token (PrivHost.currentToken) can hand off a binder; anything else is dropped.
 */
class PrivServerReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != PrivPolicy.ACTION_BINDER_HANDOFF) return

        val token = intent.getStringExtra(PrivPolicy.EXTRA_TOKEN)
        val expected = PrivHost.currentToken
        if (expected == null || token != expected) {
            return // stale or forged handoff; silently drop it
        }

        val binder = intent.extras?.getBinder(PrivPolicy.EXTRA_BINDER) ?: return
        PrivHost.attach(binder)
        PrivHost.currentToken = null // one-shot: this token is now spent
    }
}
