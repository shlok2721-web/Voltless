package com.voltless.priv

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Declared in the manifest with exported="false" — defence in depth on top of the token check
 * below, which is the real guard: only a process that was just launched by our own Starter knows
 * the current token (PrivHost.currentToken), so a forged broadcast from another app is ignored
 * even though delivery of an explicit broadcast from a shell/root sender isn't blocked by
 * exported="false" the way it would be from another regular app.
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
