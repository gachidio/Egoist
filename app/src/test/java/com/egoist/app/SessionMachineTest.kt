package com.egoist.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionMachineTest {
    private val machine = SessionMachine()

    @Test
    fun activationIsIdempotentAndDisarmClearsState() {
        assertEquals(Mode.DISARMED, machine.state.value.mode)
        assertNull(machine.begin(automatic = true))
        assertTrue(machine.arm())
        assertFalse(machine.arm())
        assertEquals(Mode.STARTING, machine.state.value.mode)
        assertFalse(machine.state.value.canStartEdit)
        assertNull(machine.begin(automatic = false))
        machine.listening()
        assertEquals(Mode.LISTENING, machine.state.value.mode)
        machine.disarm()
        assertEquals(UiState(), machine.state.value)
    }

    @Test
    fun manualDisarmedPlaybackCountsOnceAndCompletesToDisarmed() {
        val id = requireNotNull(machine.begin(automatic = false))
        assertEquals(Mode.PLAYING, machine.state.value.mode)
        assertFalse(machine.state.value.armed)
        assertTrue(machine.audioStarted(id))
        assertFalse(machine.audioStarted(id))
        assertNull(machine.begin(automatic = false))
        assertTrue(machine.finish(id))
        assertEquals(Mode.DISARMED, machine.state.value.mode)
        assertFalse(machine.audioStarted(id))
    }

    @Test
    fun armedPlaybackCancellationAndCompletionBothResumeListening() {
        machine.arm()
        machine.listening()
        val first = requireNotNull(machine.begin(automatic = true))
        assertNull(machine.begin(automatic = true))
        assertTrue(machine.finish(first))
        assertEquals(Mode.STARTING, machine.state.value.mode)
        machine.listening()
        val second = requireNotNull(machine.begin(automatic = false))
        assertFalse(machine.finish(first))
        assertTrue(machine.audioStarted(second))
        assertTrue(machine.finish(second))
        machine.listening()
        assertEquals(Mode.LISTENING, machine.state.value.mode)
    }

    @Test
    fun manualRetriggerDuringMicrophoneRestartIgnoresOldPlaybackCallbacks() {
        machine.arm()
        machine.listening()
        val old = requireNotNull(machine.begin(automatic = true))
        assertTrue(machine.finish(old))
        assertEquals(Mode.STARTING, machine.state.value.mode)
        assertTrue(machine.state.value.canStartEdit)
        assertNull(machine.begin(automatic = true))
        val current = requireNotNull(machine.begin(automatic = false))
        machine.listening()
        assertFalse(machine.finish(old, error = 10))
        assertFalse(machine.audioStarted(old))
        machine.speakerUnavailable(old, true)
        assertFalse(machine.state.value.speakerUnavailable)
        assertEquals(Mode.PLAYING, machine.state.value.mode)
        assertTrue(machine.audioStarted(current))
        assertTrue(machine.finish(current))
        assertEquals(Mode.STARTING, machine.state.value.mode)
    }

    @Test
    fun failedSoundtrackEndsTheSessionAndFailureNeverCountsAsStart() {
        val id = requireNotNull(machine.begin(automatic = false))
        assertTrue(machine.finish(id, error = 10))
        assertEquals(Mode.ERROR, machine.state.value.mode)
        assertEquals(10, machine.state.value.error)
        assertFalse(machine.audioStarted(id))
        assertNotNull(machine.begin(automatic = false))
    }

    @Test
    fun deactivationInvalidatesPendingPlaybackCallbacks() {
        machine.arm()
        machine.listening()
        val id = requireNotNull(machine.begin(automatic = true))
        machine.disarm()
        assertFalse(machine.audioStarted(id))
        assertFalse(machine.finish(id))
        assertEquals(UiState(), machine.state.value)
    }

    @Test
    fun rejectedMicrophonePermissionLeavesMonitoringOff() {
        machine.error(15)
        assertEquals(Mode.ERROR, machine.state.value.mode)
        assertEquals(15, machine.state.value.error)
        assertFalse(machine.state.value.armed)
        assertNull(machine.begin(automatic = true))
        assertTrue(machine.arm())
    }

    @Test
    fun surfaceReattachmentUsesSoundtrackPositionAcrossLoopScenarios() {
        assertEquals(3_000L, videoPosition(18_000L, 5_000L))
        assertEquals(10_000L, videoPosition(10_000L, 30_000L))
        assertEquals(0L, videoPosition(15_000L, 15_000L))
        assertEquals(0L, videoPosition(10_000L, 5_000L))
        assertEquals(0L, videoPosition(18_000L, -1L))
    }

    @Test
    fun missingSpeakerCanChangeWithoutClosingPlayback() {
        val id = requireNotNull(machine.begin(automatic = false))
        machine.speakerUnavailable(id, true)
        assertTrue(machine.state.value.speakerUnavailable)
        assertEquals(Mode.PLAYING, machine.state.value.mode)
        assertTrue(machine.finish(id))
        assertFalse(machine.state.value.speakerUnavailable)
    }
}
