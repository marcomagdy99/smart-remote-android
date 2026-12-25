package com.antigravity.smartremote

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Sleep timer that outlives the app process.
 *
 * The alarm lives in AlarmManager, so a 60-minute sleep still powers the TV and the receiver off
 * after Android has reclaimed the activity. It is an inexact allow-while-idle alarm: a power-off
 * that lands a minute late is fine, and this way the timer needs no exact-alarm permission.
 */
object SleepTimerHelper {
    const val ACT_SLEEP_OFF = "com.antigravity.smartremote.SLEEP_OFF"
    private const val REQ_CODE = 4401

    fun schedule(ctx: Context, triggerAtMs: Long) {
        val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, pendingIntent(ctx))
    }

    fun cancel(ctx: Context) {
        val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val pi = pendingIntent(ctx)
        am.cancel(pi)
        pi.cancel()
    }

    private fun pendingIntent(ctx: Context): PendingIntent {
        val intent = Intent(ctx, SleepTimerReceiver::class.java).apply { action = ACT_SLEEP_OFF }
        return PendingIntent.getBroadcast(
            ctx, REQ_CODE, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }
}

class SleepTimerReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != SleepTimerHelper.ACT_SLEEP_OFF) return
        val pending = goAsync()
        val tv = RemoteClients.tv(context)
        val senator = RemoteClients.senator(context)
        tv.sendKey("KEY_POWER") {
            senator.sendKey("POWER") { pending.finish() }
        }
    }
}
