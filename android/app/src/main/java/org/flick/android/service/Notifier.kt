package org.flick.android.service

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import org.flick.android.R
import org.flick.android.ui.MainActivity

object Notifier {
    const val CH_TRANSFER = "transfers"
    const val CH_RECEIVED = "received"
    private var nextId = 100

    fun createChannels(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH_TRANSFER, ctx.getString(R.string.channel_transfers), NotificationManager.IMPORTANCE_LOW))
        nm.createNotificationChannel(NotificationChannel(CH_RECEIVED, ctx.getString(R.string.channel_received), NotificationManager.IMPORTANCE_DEFAULT))
    }

    fun openApp(ctx: Context, tab: String = "activity"): PendingIntent = PendingIntent.getActivity(
        ctx, tab.hashCode(), Intent(ctx, MainActivity::class.java).putExtra("tab", tab).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun allowed(ctx: Context) = ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    fun text(ctx: Context, from: String, kind: String, content: String) {
        if (!allowed(ctx)) return
        val n = NotificationCompat.Builder(ctx, CH_RECEIVED)
            .setSmallIcon(R.drawable.ic_flick)
            .setContentTitle(if (kind == "url") ctx.getString(R.string.notif_link_from, from) else ctx.getString(R.string.notif_text_from, from))
            .setContentText(content.take(200))
            .setStyle(NotificationCompat.BigTextStyle().bigText(content.take(1000)))
            .setContentIntent(openApp(ctx))
            .setAutoCancel(true)
            .build()
        runCatching { NotificationManagerCompat.from(ctx).notify(nextId++, n) }
    }

    fun received(ctx: Context, from: String, what: String) {
        if (!allowed(ctx)) return
        val n = NotificationCompat.Builder(ctx, CH_RECEIVED)
            .setSmallIcon(R.drawable.ic_flick)
            .setContentTitle(ctx.getString(R.string.notif_file_from, from))
            .setContentText(ctx.getString(R.string.notif_saved, what))
            .setContentIntent(openApp(ctx))
            .setAutoCancel(true)
            .build()
        runCatching { NotificationManagerCompat.from(ctx).notify(nextId++, n) }
    }
}
