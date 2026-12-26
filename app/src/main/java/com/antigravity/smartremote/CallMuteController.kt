package com.antigravity.smartremote

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.telephony.TelephonyManager
import java.util.concurrent.Executors

/**
 * Android glue for [CallMutePolicy].
 *
 * Mechanism: a manifest-registered receiver for ACTION_PHONE_STATE_CHANGED, which is on
 * Android's implicit-broadcast exception list, so it fires with the app in the
 * background, after reboot, and even if the process was killed — no permanent
 * foreground service or notification. READ_PHONE_STATE is required to receive it and
 * is requested only when the user turns the feature on. Caller numbers are never read:
 * the number extra is not touched and READ_CALL_LOG is not declared.
 *
 * Scope: ordinary phone calls only. WhatsApp/VoIP calls do not change telephony call
 * state; detecting them would need notification-listener or audio-mode polling with a
 * live process, so they are deliberately out of scope.
 *
 * All work is serialized on one thread and the saved volume is committed to prefs
 * before the TV is ducked, so a killed process or a missed broadcast can always be
 * reconciled later (call end, app open, reboot) instead of leaving the TV muted.
 */
object CallMuteController {

    const val KEY_ENABLED = "call_mute_enabled"
    private const val KEY_CALL_ACTIVE = "call_mute_call_active"
    private const val KEY_SAVED_VOLUME = "call_mute_saved_volume"
    private const val KEY_DUCKED_VOLUME = "call_mute_ducked_volume"
    private const val KEY_PENDING_RESTORE = "call_mute_pending_restore"
    private const val KEY_MUTE_ATTEMPTED = "call_mute_attempted"
    private const val KEY_TV_IP = "call_mute_tv_ip"

    // A LAN TV answers in milliseconds; bounding each call keeps the whole
    // read+set sequence inside a broadcast receiver's goAsync window.
    private const val VOLUME_TIMEOUT_MS = 3_000L

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "call-mute").apply { isDaemon = true }
    }

    fun hasPermission(context: Context): Boolean =
        context.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) ==
            PackageManager.PERMISSION_GRANTED

    fun isEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_ENABLED, false)

    /** A ducked level is still waiting to be restored. */
    fun hasSavedLevel(context: Context): Boolean =
        prefs(context).getInt(KEY_SAVED_VOLUME, -1) >= 0

    /** Verified current call state, or null without permission. Never reads numbers. */
    private fun actualCallEvent(context: Context): CallMutePolicy.CallEvent? {
        if (!hasPermission(context)) return null
        val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
            ?: return null
        @Suppress("DEPRECATION")
        return when (tm.callState) {
            TelephonyManager.CALL_STATE_RINGING -> CallMutePolicy.CallEvent.RINGING
            TelephonyManager.CALL_STATE_OFFHOOK -> CallMutePolicy.CallEvent.OFFHOOK
            else -> CallMutePolicy.CallEvent.IDLE
        }
    }

    /**
     * Entry point for the phone-state broadcast. The broadcast extra is not trusted
     * (any app can send an explicit intent to an exported receiver); the real call
     * state is verified through TelephonyManager, so a spoofed event does nothing.
     */
    fun onPhoneStateBroadcast(context: Context, done: () -> Unit) {
        val app = context.applicationContext
        executor.execute {
            try {
                val event = actualCallEvent(app)
                if (event != null) {
                    val (next, action) = CallMutePolicy.onCallEvent(load(app), event)
                    save(app, next)
                    execute(app, action)
                }
            } catch (_: Exception) {
                // State in prefs stays consistent; reconciliation retries restore.
            } finally {
                done()
            }
        }
    }

    fun setEnabled(context: Context, enabled: Boolean, done: () -> Unit = {}) {
        val app = context.applicationContext
        executor.execute {
            try {
                var state = load(app)
                // Sync with reality so enabling mid-call ducks and disabling mid-call
                // restores, even if an event was missed.
                actualCallEvent(app)?.let { event ->
                    state = state.copy(
                        callActive = event != CallMutePolicy.CallEvent.IDLE
                    )
                }
                val (next, action) = CallMutePolicy.onEnabledChanged(state, enabled)
                save(app, next)
                execute(app, action)
            } catch (_: Exception) {
            } finally {
                done()
            }
        }
    }

    /**
     * App-open / reboot reconciliation: restore a level whose call already ended, or
     * duck if a call is somehow already in progress. Without permission the feature
     * cannot be running a call, so a leftover saved level is restored.
     */
    fun reconcile(context: Context, done: () -> Unit = {}) {
        val app = context.applicationContext
        executor.execute {
            try {
                val state = load(app)
                if (state.savedVolume == null && !state.enabled) return@execute
                val event = actualCallEvent(app)
                val callActiveNow = event != null && event != CallMutePolicy.CallEvent.IDLE
                val (next, action) = CallMutePolicy.onReconcile(state, callActiveNow)
                save(app, next)
                execute(app, action)
            } catch (_: Exception) {
            } finally {
                done()
            }
        }
    }

    private fun execute(context: Context, action: CallMutePolicy.Action) {
        when (action) {
            is CallMutePolicy.Action.None -> Unit
            is CallMutePolicy.Action.ReadAndMute -> {
                val tv = SamsungClient(context)
                val targetIp = tv.ip
                val volume = tv.getVolumeBlocking(targetIp, VOLUME_TIMEOUT_MS).getOrNull()
                val (next, setAction) =
                    CallMutePolicy.onVolumeReadForMute(load(context), volume)
                if (setAction is CallMutePolicy.Action.SetVolume) {
                    // Persist the saved level (and which TV it belongs to) BEFORE
                    // ducking, so a killed process can still restore it later.
                    save(context, next, tvIp = targetIp)
                    val ok = tv.setVolumeBlocking(
                        targetIp, setAction.volume, VOLUME_TIMEOUT_MS
                    ).isSuccess
                    save(context, CallMutePolicy.onMuteSetResult(load(context), ok))
                } else {
                    save(context, next)
                }
            }
            is CallMutePolicy.Action.ReadAndRestore -> {
                val savedIp = prefs(context).getString(KEY_TV_IP, null)
                val tv = SamsungClient(context, ipOverride = savedIp)
                val targetIp = tv.ip
                val current = tv.getVolumeBlocking(targetIp, VOLUME_TIMEOUT_MS).getOrNull()
                val (next, setAction) =
                    CallMutePolicy.onVolumeReadForRestore(load(context), current)
                save(context, next)
                if (setAction is CallMutePolicy.Action.SetVolume) {
                    val ok = tv.setVolumeBlocking(
                        targetIp, setAction.volume, VOLUME_TIMEOUT_MS
                    ).isSuccess
                    save(context, CallMutePolicy.onRestoreSetResult(load(context), ok))
                }
            }
            is CallMutePolicy.Action.SetVolume -> Unit // handled inside read actions
        }
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences("remote_prefs", Context.MODE_PRIVATE)

    private fun load(context: Context): CallMutePolicy.State {
        val p = prefs(context)
        return CallMutePolicy.State(
            enabled = p.getBoolean(KEY_ENABLED, false),
            callActive = p.getBoolean(KEY_CALL_ACTIVE, false),
            savedVolume = p.getInt(KEY_SAVED_VOLUME, -1).takeIf { it >= 0 },
            duckedVolume = p.getInt(KEY_DUCKED_VOLUME, -1).takeIf { it >= 0 },
            pendingRestore = p.getBoolean(KEY_PENDING_RESTORE, false),
            muteAttempted = p.getBoolean(KEY_MUTE_ATTEMPTED, false)
        )
    }

    private fun save(context: Context, state: CallMutePolicy.State, tvIp: String? = null) {
        // commit(), not apply(): this state is the only record that the TV was ducked
        // and what to restore, so it must survive the process being killed.
        val editor = prefs(context).edit()
            .putBoolean(KEY_ENABLED, state.enabled)
            .putBoolean(KEY_CALL_ACTIVE, state.callActive)
            .putBoolean(KEY_PENDING_RESTORE, state.pendingRestore)
            .putBoolean(KEY_MUTE_ATTEMPTED, state.muteAttempted)
        if (state.savedVolume != null) editor.putInt(KEY_SAVED_VOLUME, state.savedVolume)
        else editor.remove(KEY_SAVED_VOLUME)
        if (state.duckedVolume != null) editor.putInt(KEY_DUCKED_VOLUME, state.duckedVolume)
        else editor.remove(KEY_DUCKED_VOLUME)
        if (tvIp != null) editor.putString(KEY_TV_IP, tvIp)
        if (state.savedVolume == null) editor.remove(KEY_TV_IP)
        editor.commit()
    }
}

/**
 * Manifest receiver for phone call state. Exported because the system delivers this
 * broadcast; the controller verifies the real call state, so forged intents are inert.
 * goAsync keeps the process alive for the short serialized volume work.
 */
class CallStateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != TelephonyManager.ACTION_PHONE_STATE_CHANGED) return
        // Stay asleep when the feature is off and nothing is waiting to be restored.
        if (!CallMuteController.isEnabled(context) &&
            !CallMuteController.hasSavedLevel(context)
        ) return
        val pending = goAsync()
        CallMuteController.onPhoneStateBroadcast(context) { pending.finish() }
    }
}
