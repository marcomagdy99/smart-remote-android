package com.antigravity.smartremote

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat

object EpgReminderHelper {
    private const val CHANNEL_ID = "epg_reminders"
    const val ACT_REMIND = "com.antigravity.smartremote.EPG_REMIND"
    const val ACT_ZAP = "com.antigravity.smartremote.EPG_ZAP"

    fun schedule(ctx: Context, serviceId: String, chName: String, title: String, triggerAtMs: Long) {
        val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val reqCode = (serviceId + title + triggerAtMs).hashCode()
        val intent = Intent(ctx, EpgReminderReceiver::class.java).apply {
            action = ACT_REMIND
            putExtra("serviceId", serviceId)
            putExtra("chName", chName)
            putExtra("title", title)
            putExtra("notifId", reqCode)
        }
        val pi = PendingIntent.getBroadcast(
            ctx, reqCode, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        am.set(AlarmManager.RTC_WAKEUP, triggerAtMs, pi)
    }

    fun showReminder(ctx: Context, serviceId: String, chName: String, title: String, notifId: Int) {
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(CHANNEL_ID, "EPG Match Reminders", NotificationManager.IMPORTANCE_HIGH)
            nm.createNotificationChannel(ch)
        }
        val zapIntent = Intent(ctx, EpgReminderReceiver::class.java).apply {
            action = ACT_ZAP
            putExtra("serviceId", serviceId)
            putExtra("notifId", notifId)
        }
        val zapPi = PendingIntent.getBroadcast(
            ctx, notifId + 1, zapIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val openIntent = Intent(ctx, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPi = PendingIntent.getActivity(
            ctx, notifId + 2, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notif = NotificationCompat.Builder(ctx, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notif_remote)
            .setContentTitle("Starting in 5 min: $title")
            .setContentText("Channel: $chName")
            .setContentIntent(openPi)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .addAction(0, "Switch Now", zapPi)
            .build()
        nm.notify(notifId, notif)
    }
}

class EpgReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            EpgReminderHelper.ACT_REMIND -> {
                val sid = intent.getStringExtra("serviceId") ?: return
                val ch = intent.getStringExtra("chName") ?: "Channel"
                val title = intent.getStringExtra("title") ?: "Program"
                val nid = intent.getIntExtra("notifId", 9001)
                EpgReminderHelper.showReminder(context, sid, ch, title, nid)
            }
            EpgReminderHelper.ACT_ZAP -> {
                val sid = intent.getStringExtra("serviceId") ?: return
                val nid = intent.getIntExtra("notifId", 9001)
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                nm.cancel(nid)
                val pending = goAsync()
                RemoteClients.senator(context).switchChannel(sid) { pending.finish() }
            }
        }
    }
}
