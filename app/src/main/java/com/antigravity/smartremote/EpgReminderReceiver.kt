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
import org.json.JSONObject

object EpgReminderHelper {
    private const val CHANNEL_ID = "epg_reminders"
    private const val STORE = "epg_reminders"
    const val ACT_REMIND = "com.antigravity.smartremote.EPG_REMIND"
    const val ACT_ZAP = "com.antigravity.smartremote.EPG_ZAP"

    fun schedule(ctx: Context, serviceId: String, chName: String, title: String, triggerAtMs: Long) {
        val reqCode = (serviceId + title + triggerAtMs).hashCode()
        arm(ctx, reqCode, serviceId, chName, title, triggerAtMs)
        remember(ctx, reqCode, serviceId, chName, title, triggerAtMs)
    }

    /** Re-arms every stored reminder that is still in the future; past ones are dropped. */
    fun rescheduleAll(ctx: Context) {
        val prefs = ctx.getSharedPreferences(STORE, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val editor = prefs.edit()
        for (key in prefs.all.keys.toList()) {
            val reqCode = key.toIntOrNull()
            val rec = try {
                JSONObject(prefs.getString(key, "") ?: "")
            } catch (_: Exception) {
                null
            }
            val at = rec?.optLong("at", 0L) ?: 0L
            if (reqCode == null || rec == null || at <= now) {
                editor.remove(key)
                continue
            }
            arm(ctx, reqCode, rec.optString("sid"), rec.optString("ch"), rec.optString("title"), at)
        }
        editor.apply()
    }

    private fun arm(ctx: Context, reqCode: Int, serviceId: String, chName: String, title: String, triggerAtMs: Long) {
        val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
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
        // set() is inexact from Android 12 on, so a "5 minutes before" reminder could land after
        // the show started. Exact alarms need a permission on API 34; without it, fall back to an
        // allow-while-idle inexact alarm rather than dropping the reminder.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !am.canScheduleExactAlarms()) {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, pi)
        } else {
            am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, pi)
        }
    }

    private fun remember(ctx: Context, reqCode: Int, serviceId: String, chName: String, title: String, triggerAtMs: Long) {
        val rec = JSONObject().apply {
            put("sid", serviceId)
            put("ch", chName)
            put("title", title)
            put("at", triggerAtMs)
        }
        ctx.getSharedPreferences(STORE, Context.MODE_PRIVATE).edit()
            .putString(reqCode.toString(), rec.toString()).apply()
    }

    internal fun forget(ctx: Context, reqCode: Int) {
        ctx.getSharedPreferences(STORE, Context.MODE_PRIVATE).edit()
            .remove(reqCode.toString()).apply()
    }

    /** Android 13+ drops a post from an app that lacks POST_NOTIFICATIONS. */
    fun canPostNotifications(ctx: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
        return ctx.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
    }

    fun showReminder(ctx: Context, serviceId: String, chName: String, title: String, notifId: Int) {
        if (!canPostNotifications(ctx)) return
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
                EpgReminderHelper.forget(context, nid)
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
