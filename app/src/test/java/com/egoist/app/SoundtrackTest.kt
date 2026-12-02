package com.egoist.app

import androidx.media3.common.PlaybackException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SoundtrackTest {
    @Test
    fun replacementInputFailureRetriesBundledBeforePlaybackOnly() {
        val failure = playbackFailureForCode(PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND)
        assertEquals(PlaybackFailure.INPUT, failure)
        assertTrue(failure.retryBundledSoundtrack(usingBundled = false, audioStarted = false))
        assertFalse(failure.retryBundledSoundtrack(usingBundled = true, audioStarted = false))
        assertFalse(failure.retryBundledSoundtrack(usingBundled = false, audioStarted = true))
    }

    @Test
    fun focusAndAudioOutputFailuresDoNotRetryAnotherFile() {
        val output = playbackFailureForCode(PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED)
        assertEquals(PlaybackFailure.OUTPUT, output)
        assertFalse(output.retryBundledSoundtrack(usingBundled = false, audioStarted = false))
        assertFalse(PlaybackFailure.FOCUS.retryBundledSoundtrack(usingBundled = false, audioStarted = false))
        assertFalse(PlaybackFailure.AUDIO_MODE.retryBundledSoundtrack(usingBundled = false, audioStarted = false))
    }

    @Test
    fun unsupportedDecoderCanRetryTheBundledSoundtrack() {
        val failure = playbackFailureForCode(PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED)
        assertEquals(PlaybackFailure.DECODER, failure)
        assertTrue(failure.retryBundledSoundtrack(usingBundled = false, audioStarted = false))
    }

    @Test
    fun rejectsHeadphonesEvenWhenSpeakerIsAlsoRouted() {
        assertNull(verifiedSpeakerId(listOf(1, 2), setOf(1), listOf(1), false))
    }

    @Test
    fun rejectsSpeakerTrackWhenMusicStreamTargetsHeadphones() {
        assertNull(verifiedSpeakerId(listOf(1), setOf(1), listOf(2), false))
    }

    @Test
    fun acceptsExclusiveSpeakerTrackWhenIndependentMusicStreamTargetsHeadphones() {
        assertEquals(1, verifiedSpeakerId(listOf(1), setOf(1), listOf(2), false, actualRouteIsComplete = true))
        assertEquals(false, musicVolumeTargetsSpeaker(1, listOf(2), false))
    }

    @Test
    fun rejectsCompleteTrackRouteWhenSpeakerAndHeadphonesAreBothRouted() {
        assertNull(verifiedSpeakerId(listOf(1, 2), setOf(1), listOf(1), false, actualRouteIsComplete = true))
    }

    @Test
    fun keepsZeroVolumeSilentEvenWhenSystemVolumeIsAvailable() {
        assertEquals(0f, soundtrackTrackGain(0, systemVolumeReady = true, actualRouteIsComplete = true))
    }

    @Test
    fun fallsBackToPerTrackGainOnlyWhenActualRouteIsComplete() {
        assertEquals(0.6f, soundtrackTrackGain(60, systemVolumeReady = false, actualRouteIsComplete = true))
        assertNull(soundtrackTrackGain(60, systemVolumeReady = false, actualRouteIsComplete = false))
        assertEquals(1f, soundtrackTrackGain(60, systemVolumeReady = true, actualRouteIsComplete = false))
    }

    @Test
    fun acceptsSpeakerWithConnectedAccessoryWhenMusicRouteCorroboratesIt() {
        assertEquals(1, verifiedSpeakerId(listOf(1), setOf(1), listOf(1), false))
    }

    @Test
    fun rejectsLegacySpeakerRouteWhenAnotherMediaEndpointIsAvailable() {
        assertNull(verifiedSpeakerId(listOf(1), setOf(1), null, false))
    }

    @Test
    fun acceptsLegacySpeakerRouteWhenItIsTheOnlyMediaEndpoint() {
        assertEquals(1, verifiedSpeakerId(listOf(1), setOf(1), null, true))
    }

    @Test
    fun restoresVolumeOnlyWhileTheAppOwnsTheCurrentValue() {
        val ownership = SpeakerVolumeOwnership()
        ownership.recordChange(previous = 4, applied = 11)
        assertEquals(4, ownership.originalIfOwned(current = 11))
        assertNull(ownership.originalIfOwned(current = 9))
        assertNull(ownership.originalIfOwned(current = 11))
    }

    @Test
    fun leavesTheVolumeAloneWhenTheRequestedValueWasAlreadySet() {
        val ownership = SpeakerVolumeOwnership()
        ownership.recordChange(previous = 11, applied = 11)
        assertNull(ownership.originalIfOwned(current = 11))
    }
}
