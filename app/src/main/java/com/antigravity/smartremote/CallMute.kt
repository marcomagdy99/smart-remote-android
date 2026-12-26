package com.antigravity.smartremote

/**
 * Pure state machine for "Mute TV during calls". No Android, no network: the controller
 * feeds it call events and volume results and executes the actions it returns, so every
 * edge case (second call, manual volume change, failed reads, disabling mid-call) is
 * unit-testable on the JVM.
 *
 * The TV is ducked to [DUCKED_VOLUME] with an absolute SetVolume instead of the KEY_MUTE
 * toggle, whose current state is unknowable; the exact previous level is saved first and
 * restored afterwards. A saved level exists only between a successful read of a non-zero
 * volume and its restore, so nothing is ever restored that was not actually taken away.
 */
object CallMutePolicy {

    const val DUCKED_VOLUME = 0

    enum class CallEvent { RINGING, OFFHOOK, IDLE }

    data class State(
        val enabled: Boolean = false,
        /** A call is ringing or in progress, as far as the last verified event says. */
        val callActive: Boolean = false,
        /** Exact TV volume before ducking; null when we have not ducked anything. */
        val savedVolume: Int? = null,
        /** Level we set when ducking, used to spot a manual change during the call. */
        val duckedVolume: Int? = null,
        /** Restore was due but the TV could not be read/set; retry when it is reachable. */
        val pendingRestore: Boolean = false,
        /**
         * Ducking was already attempted for this call and deliberately not applied
         * (volume was zero, TV unreachable, or set failed). Reconciliation must not
         * retry and override a level Marco then chose manually during the call.
         */
        val muteAttempted: Boolean = false
    )

    sealed class Action {
        object None : Action()
        /** Read the TV volume, then report it to [onVolumeReadForMute]. */
        object ReadAndMute : Action()
        /** Read the TV volume, then report it to [onVolumeReadForRestore]. */
        object ReadAndRestore : Action()
        data class SetVolume(val volume: Int) : Action()
    }

    fun onCallEvent(state: State, event: CallEvent): Pair<State, Action> = when (event) {
        CallEvent.RINGING, CallEvent.OFFHOOK -> {
            // Duplicate events and a second call during the first change nothing: the
            // saved level from the first call must never be overwritten by reading the
            // already-ducked volume.
            if (state.callActive) state to Action.None
            else {
                val active = state.copy(
                    callActive = true, pendingRestore = false, muteAttempted = false
                )
                // If a restore was still pending, the TV is still ducked and the saved
                // level is still the right one to restore after this call.
                if (active.enabled && active.savedVolume == null) active to Action.ReadAndMute
                else active to Action.None
            }
        }
        CallEvent.IDLE -> {
            val idle = state.copy(callActive = false, muteAttempted = false)
            if (idle.savedVolume != null) idle to Action.ReadAndRestore
            else idle to Action.None
        }
    }

    /**
     * Result of reading the TV volume at call start. [volume] null means the TV did not
     * answer: nothing is saved and nothing is ducked, so no blind restore can follow.
     * A volume already at zero needs no ducking and no restore.
     */
    fun onVolumeReadForMute(state: State, volume: Int?): Pair<State, Action> {
        if (!state.callActive || !state.enabled || state.savedVolume != null) {
            return state to Action.None
        }
        if (volume == null || volume <= DUCKED_VOLUME) {
            return state.copy(muteAttempted = true) to Action.None
        }
        val ducking = state.copy(savedVolume = volume, duckedVolume = DUCKED_VOLUME)
        return ducking to Action.SetVolume(DUCKED_VOLUME)
    }

    /** If ducking itself failed, forget the saved level: the TV was never muted by us. */
    fun onMuteSetResult(state: State, success: Boolean): State =
        if (success) state
        else state.copy(
            savedVolume = null, duckedVolume = null,
            pendingRestore = false, muteAttempted = true
        )

    /**
     * Result of reading the TV volume when restore is due. If the current level is not
     * the one we set, Marco changed it manually during the call and his level wins.
     * If the TV cannot be read, restore stays pending instead of guessing.
     */
    fun onVolumeReadForRestore(state: State, currentVolume: Int?): Pair<State, Action> {
        val saved = state.savedVolume ?: return state to Action.None
        // Mid-call restore only happens when the feature was just turned off.
        if (state.callActive && state.enabled) return state to Action.None
        if (currentVolume == null) {
            return state.copy(pendingRestore = true) to Action.None
        }
        if (currentVolume != state.duckedVolume) {
            return state.copy(
                savedVolume = null, duckedVolume = null, pendingRestore = false
            ) to Action.None
        }
        return state to Action.SetVolume(saved)
    }

    fun onRestoreSetResult(state: State, success: Boolean): State =
        if (success) state.copy(savedVolume = null, duckedVolume = null, pendingRestore = false)
        else state.copy(pendingRestore = true)

    /**
     * Turning the feature off mid-call restores immediately; turning it on mid-call
     * ducks for the rest of that call. Either way the saved level stays consistent.
     */
    fun onEnabledChanged(state: State, enabled: Boolean): Pair<State, Action> {
        val next = state.copy(enabled = enabled, muteAttempted = false)
        return when {
            !enabled && next.savedVolume != null -> next to Action.ReadAndRestore
            enabled && next.callActive && next.savedVolume == null ->
                next to Action.ReadAndMute
            else -> next to Action.None
        }
    }

    /**
     * App-open / reboot reconciliation: a saved level with no call in progress means a
     * restore was missed (process killed, broadcast lost, TV unreachable at call end),
     * so the TV must not stay ducked forever.
     */
    fun onReconcile(state: State, callActiveNow: Boolean): Pair<State, Action> {
        val synced = state.copy(callActive = callActiveNow)
        return when {
            !callActiveNow && synced.savedVolume != null -> synced to Action.ReadAndRestore
            callActiveNow && synced.enabled && synced.savedVolume == null &&
                !synced.muteAttempted ->
                synced to Action.ReadAndMute
            else -> synced to Action.None
        }
    }
}
