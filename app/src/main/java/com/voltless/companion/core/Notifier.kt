package com.voltless.companion.core

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.voltless.companion.MainActivity
import com.voltless.companion.R
import com.voltless.companion.clipboard.ClipboardSendActivity

class Notifier(private val ctx: Context) {
    companion object {
        const val CH_STATUS = "status"
        const val CH_OFFER = "offers"
        const val ID_FG = 1
        const val ID_OFFER = 2
        const val ID_RESULT = 3
    }

    init {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH_STATUS, "Transfer status", NotificationManager.IMPORTANCE_LOW))
        nm.createNotificationChannel(NotificationChannel(CH_OFFER, "Incoming files", NotificationManager.IMPORTANCE_HIGH))
    }

    private fun openApp(): PendingIntent = PendingIntent.getActivity(
        ctx, 0, Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun serviceAction(action: String, code: Int): PendingIntent = PendingIntent.getService(
        ctx, code, Intent(ctx, TransferService::class.java).setAction(action),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    /** Opens the transparent [ClipboardSendActivity]: Android lets an app read the clipboard only while it has focus. */
    private fun sendClipboardIntent(): PendingIntent = PendingIntent.getActivity(
        ctx, 4,
        Intent(ctx, ClipboardSendActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    fun foreground(title: String, text: String, ui: TransferUi?): Notification {
        val b = NotificationCompat.Builder(ctx, CH_STATUS)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle(title).setContentText(text)
            .setContentIntent(openApp())
            .setOngoing(true).setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
        if (ui != null && ui.active) {
            if (ui.phase == Phase.TRANSFERRING && ui.size > 0) b.setProgress(100, (ui.fraction * 100).toInt(), false)
            else b.setProgress(0, 0, true)
            b.addAction(0, "Cancel", serviceAction(TransferService.ACTION_CANCEL, 3))
        } else {
            b.addAction(0, "Send clipboard", sendClipboardIntent())
        }
        return b.build()
    }

    private fun canNotify() =
        android.os.Build.VERSION.SDK_INT < 33 ||
            ctx.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    @android.annotation.SuppressLint("MissingPermission")
    fun showOffer(o: IncomingOffer) {
        if (!canNotify()) return
        val n = NotificationCompat.Builder(ctx, CH_OFFER)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("${o.from} wants to send a file")
            .setContentText("${o.name} · ${humanSize(o.size)}")
            .setContentIntent(openApp())
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setTimeoutAfter(60_000)
            .addAction(0, "Accept", serviceAction(TransferService.ACTION_ACCEPT, 1))
            .addAction(0, "Decline", serviceAction(TransferService.ACTION_DECLINE, 2))
            .build()
        NotificationManagerCompat.from(ctx).notify(ID_OFFER, n)
    }

    fun clearOffer() = NotificationManagerCompat.from(ctx).cancel(ID_OFFER)

    @android.annotation.SuppressLint("MissingPermission")
    fun showResult(title: String, text: String) {
        if (!canNotify()) return
        val n = NotificationCompat.Builder(ctx, CH_OFFER)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle(title).setContentText(text)
            .setContentIntent(openApp()).setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()
        NotificationManagerCompat.from(ctx).notify(ID_RESULT, n)
    }
}
