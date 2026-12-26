package com.antigravity.smartremote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** JVM tests for the call-mute state machine. No network, no Android. */
class CallMuteTest {

    private val enabled = CallMutePolicy.State(enabled = true)

    /** Drives a full successful duck: call starts, volume read, set to zero succeeds. */
    private fun ducked(volume: Int = 24): CallMutePolicy.State {
        val (ringing, action) = CallMutePolicy.onCallEvent(
            enabled, CallMutePolicy.CallEvent.RINGING
        )
        assertEquals(CallMutePolicy.Action.ReadAndMute, action)
        val (ducking, setAction) = CallMutePolicy.onVolumeReadForMute(ringing, volume)
        assertEquals(CallMutePolicy.Action.SetVolume(0), setAction)
        return CallMutePolicy.onMuteSetResult(ducking, success = true)
    }

    @Test
    fun `incoming call ducks and call end restores exact level`() {
        val state = ducked(24)
        assertEquals(24, state.savedVolume)
        val (idle, action) = CallMutePolicy.onCallEvent(state, CallMutePolicy.CallEvent.IDLE)
        assertEquals(CallMutePolicy.Action.ReadAndRestore, action)
        val (_, setAction) = CallMutePolicy.onVolumeReadForRestore(idle, currentVolume = 0)
        assertEquals(CallMutePolicy.Action.SetVolume(24), setAction)
        val done = CallMutePolicy.onRestoreSetResult(idle, success = true)
        assertNull(done.savedVolume)
        assertFalse(done.pendingRestore)
    }

    @Test
    fun `outgoing call ducks from offhook`() {
        val (_, action) = CallMutePolicy.onCallEvent(
            enabled, CallMutePolicy.CallEvent.OFFHOOK
        )
        assertEquals(CallMutePolicy.Action.ReadAndMute, action)
    }

    @Test
    fun `rejected or missed call restores from ringing`() {
        val state = ducked(15)
        val (idle, action) = CallMutePolicy.onCallEvent(state, CallMutePolicy.CallEvent.IDLE)
        assertEquals(CallMutePolicy.Action.ReadAndRestore, action)
        val (_, setAction) = CallMutePolicy.onVolumeReadForRestore(idle, currentVolume = 0)
        assertEquals(CallMutePolicy.Action.SetVolume(15), setAction)
    }

    @Test
    fun `duplicate events and second call never overwrite saved level`() {
        var state = ducked(24)
        // Answering, then a second call ringing during the first: no re-read, so the
        // ducked zero can never replace the real saved level.
        for (event in listOf(
            CallMutePolicy.CallEvent.OFFHOOK,
            CallMutePolicy.CallEvent.RINGING,
            CallMutePolicy.CallEvent.OFFHOOK
        )) {
            val (next, action) = CallMutePolicy.onCallEvent(state, event)
            assertEquals(CallMutePolicy.Action.None, action)
            state = next
        }
        assertEquals(24, state.savedVolume)
        // Duplicate idle after restore does nothing.
        val (idle, _) = CallMutePolicy.onCallEvent(state, CallMutePolicy.CallEvent.IDLE)
        val restored = CallMutePolicy.onRestoreSetResult(idle, success = true)
        val (_, again) = CallMutePolicy.onCallEvent(restored, CallMutePolicy.CallEvent.IDLE)
        assertEquals(CallMutePolicy.Action.None, again)
    }

    @Test
    fun `volume already zero is left alone`() {
        val (ringing, _) = CallMutePolicy.onCallEvent(enabled, CallMutePolicy.CallEvent.RINGING)
        val (next, action) = CallMutePolicy.onVolumeReadForMute(ringing, volume = 0)
        assertEquals(CallMutePolicy.Action.None, action)
        assertNull(next.savedVolume)
        val (idle, idleAction) = CallMutePolicy.onCallEvent(next, CallMutePolicy.CallEvent.IDLE)
        assertEquals(CallMutePolicy.Action.None, idleAction)
        assertNull(idle.savedVolume)
    }

    @Test
    fun `unreachable tv at call start means no duck and no blind restore`() {
        val (ringing, _) = CallMutePolicy.onCallEvent(enabled, CallMutePolicy.CallEvent.RINGING)
        val (next, action) = CallMutePolicy.onVolumeReadForMute(ringing, volume = null)
        assertEquals(CallMutePolicy.Action.None, action)
        assertNull(next.savedVolume)
        val (_, idleAction) = CallMutePolicy.onCallEvent(next, CallMutePolicy.CallEvent.IDLE)
        assertEquals(CallMutePolicy.Action.None, idleAction)
    }

    @Test
    fun `failed duck forgets saved level`() {
        val (ringing, _) = CallMutePolicy.onCallEvent(enabled, CallMutePolicy.CallEvent.RINGING)
        val (ducking, _) = CallMutePolicy.onVolumeReadForMute(ringing, volume = 24)
        val failed = CallMutePolicy.onMuteSetResult(ducking, success = false)
        assertNull(failed.savedVolume)
        val (_, idleAction) = CallMutePolicy.onCallEvent(failed, CallMutePolicy.CallEvent.IDLE)
        assertEquals(CallMutePolicy.Action.None, idleAction)
    }

    @Test
    fun `manual volume change during call is not overridden`() {
        val state = ducked(24)
        val (idle, _) = CallMutePolicy.onCallEvent(state, CallMutePolicy.CallEvent.IDLE)
        // Marco raised the volume to 10 himself during the call.
        val (next, action) = CallMutePolicy.onVolumeReadForRestore(idle, currentVolume = 10)
        assertEquals(CallMutePolicy.Action.None, action)
        assertNull(next.savedVolume)
    }

    @Test
    fun `unreachable tv at call end keeps restore pending for reconcile`() {
        val state = ducked(24)
        val (idle, _) = CallMutePolicy.onCallEvent(state, CallMutePolicy.CallEvent.IDLE)
        val (pending, action) = CallMutePolicy.onVolumeReadForRestore(idle, currentVolume = null)
        assertEquals(CallMutePolicy.Action.None, action)
        assertTrue(pending.pendingRestore)
        assertEquals(24, pending.savedVolume)
        // Later, with no call active, reconciliation retries the restore.
        val (_, retry) = CallMutePolicy.onReconcile(pending, callActiveNow = false)
        assertEquals(CallMutePolicy.Action.ReadAndRestore, retry)
    }

    @Test
    fun `failed restore set stays pending`() {
        val state = ducked(24)
        val (idle, _) = CallMutePolicy.onCallEvent(state, CallMutePolicy.CallEvent.IDLE)
        val pending = CallMutePolicy.onRestoreSetResult(idle, success = false)
        assertTrue(pending.pendingRestore)
        assertEquals(24, pending.savedVolume)
    }

    @Test
    fun `new call while restore pending keeps original saved level`() {
        val state = ducked(24)
        val (idle, _) = CallMutePolicy.onCallEvent(state, CallMutePolicy.CallEvent.IDLE)
        val (pending, _) = CallMutePolicy.onVolumeReadForRestore(idle, currentVolume = null)
        val (ringing, action) =
            CallMutePolicy.onCallEvent(pending, CallMutePolicy.CallEvent.RINGING)
        assertEquals(CallMutePolicy.Action.None, action)
        assertEquals(24, ringing.savedVolume)
        val (idle2, restore) = CallMutePolicy.onCallEvent(ringing, CallMutePolicy.CallEvent.IDLE)
        assertEquals(CallMutePolicy.Action.ReadAndRestore, restore)
        val (_, setAction) = CallMutePolicy.onVolumeReadForRestore(idle2, currentVolume = 0)
        assertEquals(CallMutePolicy.Action.SetVolume(24), setAction)
    }

    @Test
    fun `disabling mid-call restores immediately`() {
        val state = ducked(24)
        val (off, action) = CallMutePolicy.onEnabledChanged(state, enabled = false)
        assertEquals(CallMutePolicy.Action.ReadAndRestore, action)
        assertTrue(off.callActive)
        val (_, setAction) = CallMutePolicy.onVolumeReadForRestore(off, currentVolume = 0)
        assertEquals(CallMutePolicy.Action.SetVolume(24), setAction)
        // Call end afterwards does not restore twice.
        val restored = CallMutePolicy.onRestoreSetResult(off, success = true)
        val (_, idleAction) = CallMutePolicy.onCallEvent(restored, CallMutePolicy.CallEvent.IDLE)
        assertEquals(CallMutePolicy.Action.None, idleAction)
    }

    @Test
    fun `enabling mid-call ducks for rest of call`() {
        val (ringing, action) = CallMutePolicy.onCallEvent(
            CallMutePolicy.State(enabled = false), CallMutePolicy.CallEvent.RINGING
        )
        assertEquals(CallMutePolicy.Action.None, action)
        val (on, duckAction) = CallMutePolicy.onEnabledChanged(ringing, enabled = true)
        assertEquals(CallMutePolicy.Action.ReadAndMute, duckAction)
        val (ducking, setAction) = CallMutePolicy.onVolumeReadForMute(on, volume = 18)
        assertEquals(CallMutePolicy.Action.SetVolume(0), setAction)
        assertEquals(18, ducking.savedVolume)
    }

    @Test
    fun `disabled feature never ducks`() {
        val (_, action) = CallMutePolicy.onCallEvent(
            CallMutePolicy.State(enabled = false), CallMutePolicy.CallEvent.RINGING
        )
        assertEquals(CallMutePolicy.Action.None, action)
    }

    @Test
    fun `reconcile restores leftover level but not during a call`() {
        val state = ducked(24)
        val (_, during) = CallMutePolicy.onReconcile(state, callActiveNow = true)
        assertEquals(CallMutePolicy.Action.None, during)
        val (_, after) = CallMutePolicy.onReconcile(state, callActiveNow = false)
        assertEquals(CallMutePolicy.Action.ReadAndRestore, after)
    }

    @Test
    fun `reconcile does not re-duck after zero volume then manual raise`() {
        val (ringing, _) = CallMutePolicy.onCallEvent(enabled, CallMutePolicy.CallEvent.RINGING)
        val (attempted, _) = CallMutePolicy.onVolumeReadForMute(ringing, volume = 0)
        assertTrue(attempted.muteAttempted)
        // Marco raises the volume himself and opens the app mid-call.
        val (_, action) = CallMutePolicy.onReconcile(attempted, callActiveNow = true)
        assertEquals(CallMutePolicy.Action.None, action)
    }

    @Test
    fun `late volume read after call already ended does not duck`() {
        val (ringing, _) = CallMutePolicy.onCallEvent(enabled, CallMutePolicy.CallEvent.RINGING)
        val (idle, _) = CallMutePolicy.onCallEvent(ringing, CallMutePolicy.CallEvent.IDLE)
        val (next, action) = CallMutePolicy.onVolumeReadForMute(idle, volume = 24)
        assertEquals(CallMutePolicy.Action.None, action)
        assertNull(next.savedVolume)
    }
}
