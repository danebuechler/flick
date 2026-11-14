package org.flick.android.service

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import org.flick.android.R

/**
 * Foreground service that runs only while a transfer is active, so the transfer survives the
 * app going to the background. It does no work itself; the Repository drives the transfer.
 */
class TransferService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        val type = if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0
        runCatching { ServiceCompat.startForeground(this, NOTIF_ID, build(this, 0, 0), type) }
            .onFailure { Log.w("Flick", "foreground service refused: ${it.javaClass.simpleName}"); stopSelf() }
        return START_NOT_STICKY
    }

    companion object {
        private const val NOTIF_ID = 7
        private const val ACTION_STOP = "org.flick.android.STOP"
        @Volatile private var running = false

        private fun build(ctx: Context, done: Long, total: Long) = NotificationCompat.Builder(ctx, Notifier.CH_TRANSFER)
            .setSmallIcon(R.drawable.ic_flick)
            .setContentTitle(ctx.getString(R.string.notif_transferring))
            .setContentText(if (total > 0) "${done * 100 / total}%" else ctx.getString(R.string.notif_starting))
            .setProgress(100, if (total > 0) (done * 100 / total).toInt() else 0, total == 0L)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(Notifier.openApp(ctx))
            .build()

        fun sync(ctx: Context, active: Int) {
            if (active > 0 && !running) {
                running = true
                runCatching { ctx.startForegroundService(Intent(ctx, TransferService::class.java)) }
                    .onFailure { running = false; Log.w("Flick", "cannot start foreground service from background") }
            } else if (active == 0 && running) {
                running = false
                runCatching { ctx.startService(Intent(ctx, TransferService::class.java).setAction(ACTION_STOP)) }
            }
        }

        fun progress(ctx: Context, done: Long, total: Long) {
            if (!running) return
            runCatching { NotificationManagerCompat.from(ctx).notify(NOTIF_ID, build(ctx, done, total)) }
        }
    }
}
