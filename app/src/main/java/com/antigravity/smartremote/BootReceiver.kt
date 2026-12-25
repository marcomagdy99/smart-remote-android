package com.antigravity.smartremote

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * PendingIntents do not survive a restart, so every EPG reminder that is still in the future is
 * re-armed here after a reboot or after the app is updated.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED -> EpgReminderHelper.rescheduleAll(context.applicationContext)
        }
    }
}
