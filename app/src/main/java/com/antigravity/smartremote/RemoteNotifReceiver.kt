package com.antigravity.smartremote

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.widget.RemoteViews
import androidx.core.app.NotificationCompat

object RemoteNotifHelper {
    private const val CHANNEL_ID = "smart_remote_controls"
    private const val NOTIF_ID = 777

    const val ACT_VOL_DOWN = "com.antigravity.smartremote.VOL_DOWN"
    const val ACT_MUTE = "com.antigravity.smartremote.MUTE"
    const val ACT_VOL_UP = "com.antigravity.smartremote.VOL_UP"
    const val ACT_CH_DOWN = "com.antigravity.smartremote.CH_DOWN"
    const val ACT_CH_UP = "com.antigravity.smartremote.CH_UP"

    private fun actionPi(ctx: Context, action: String, reqCode: Int): PendingIntent {
        val intent = Intent(ctx, RemoteNotifReceiver::class.java).apply { this.action = action }
        return PendingIntent.getBroadcast(
            ctx,
            reqCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    fun show(ctx: Context) {
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(CHANNEL_ID, "Quick Remote Controls", NotificationManager.IMPORTANCE_LOW).apply {
                setShowBadge(false)
                setSound(null, null)
            }
            nm.createNotificationChannel(ch)
        }

        val rv = RemoteViews(ctx.packageName, R.layout.notif_remote).apply {
            setOnClickPendingIntent(R.id.n_vol_dn, actionPi(ctx, ACT_VOL_DOWN, 1))
            setOnClickPendingIntent(R.id.n_mute, actionPi(ctx, ACT_MUTE, 2))
            setOnClickPendingIntent(R.id.n_vol_up, actionPi(ctx, ACT_VOL_UP, 3))
            setOnClickPendingIntent(R.id.n_ch_dn, actionPi(ctx, ACT_CH_DOWN, 4))
            setOnClickPendingIntent(R.id.n_ch_up, actionPi(ctx, ACT_CH_UP, 5))
        }

        val openIntent = Intent(ctx, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPi = PendingIntent.getActivity(
            ctx,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notif = NotificationCompat.Builder(ctx, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notif_remote)
            .setContentTitle("Smart Remote")
            .setContentText("Quick TV & Receiver controls")
            .setCustomContentView(rv)
            .setCustomBigContentView(rv)
            .setStyle(NotificationCompat.DecoratedCustomViewStyle())
            .setContentIntent(openPi)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()

        nm.notify(NOTIF_ID, notif)
    }

    fun cancel(ctx: Context) {
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.cancel(NOTIF_ID)
    }
}

class RemoteNotifReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        val pending = goAsync()
        val finish = { pending.finish() }
        when (action) {
            RemoteNotifHelper.ACT_VOL_DOWN -> RemoteClients.tv(context).sendKey("KEY_VOLDOWN") { finish() }
            RemoteNotifHelper.ACT_MUTE -> RemoteClients.tv(context).sendKey("KEY_MUTE") { finish() }
            RemoteNotifHelper.ACT_VOL_UP -> RemoteClients.tv(context).sendKey("KEY_VOLUP") { finish() }
            RemoteNotifHelper.ACT_CH_DOWN -> RemoteClients.senator(context).sendKey("CH_DOWN") { finish() }
            RemoteNotifHelper.ACT_CH_UP -> RemoteClients.senator(context).sendKey("CH_UP") { finish() }
            else -> finish()
        }
    }
}
