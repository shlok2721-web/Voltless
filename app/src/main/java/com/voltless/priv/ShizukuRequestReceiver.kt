package com.voltless.priv

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat

/**
 * Fallback used when the server could not open the Shizuku consent screen directly: raises a
 * notification that opens it. Exported because the shell-uid server sends the broadcast, so the
 * text is generic — the screen itself looks up who is asking from the server by nonce.
 */
class ShizukuRequestReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val nonce = intent.getStringExtra("nonce") ?: return
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("voltless_shizuku", "Shizuku requests", NotificationManager.IMPORTANCE_HIGH))
        val open = PendingIntent.getActivity(
            context, nonce.hashCode(),
            Intent(context, com.voltless.priv.ui.ShizukuConsentActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra("nonce", nonce),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        nm.notify(
            nonce.hashCode(),
            NotificationCompat.Builder(context, "voltless_shizuku")
                .setSmallIcon(android.R.drawable.stat_sys_warning)
                .setContentTitle("An app is asking for Shizuku access")
                .setContentText("Tap to review.")
                .setContentIntent(open)
                .setAutoCancel(true)
                .build(),
        )
    }
}
