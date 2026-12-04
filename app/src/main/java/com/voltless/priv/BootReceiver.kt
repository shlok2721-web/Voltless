package com.voltless.priv

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.voltless.priv.starter.PrivMethod
import com.voltless.priv.starter.PrivStarter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * On a rooted device this makes the one-time setup actually "boot persistent": we don't need the
 * user to tap anything again, since `su` doesn't need a new pairing code. On the wireless-adb
 * path this intentionally does nothing — wireless debugging itself is switched off by the OS on
 * every reboot, and there is no way to switch it back on without the user opening Settings, so we
 * just leave PrivHost disconnected until they next open Voltless and it prompts them.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        if (PrivStarter.lastMethod(context) != PrivMethod.ROOT) return

        val pending = goAsync()
        CoroutineScope(Dispatchers.Default).launch {
            try {
                PrivStarter.resumeAfterBoot(context.applicationContext)
            } finally {
                pending.finish()
            }
        }
    }
}
