package com.egoist.app

import android.os.SystemClock
import android.util.Log
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Development-only monotonic latency trace for end-to-end activation profiling.
 *
 * Records ONLY monotonic timestamps and numeric durations (zero speech text, zero audio PCM,
 * zero user file paths). Distinguishes playback API callbacks ([playerPlayCalledNs],
 * [audioPositionAdvancingNs]) from verified speaker unmute ([speakerRouteVerifiedNs]) and
 * first rendered video frame ([firstVideoFrameNs]).
 */
internal class ActivationLatencyTrace(
    private val clockNs: () -> Long = SystemClock::elapsedRealtimeNanos,
) {
    @Volatile var captureBlockNs: Long = 0L
    @Volatile var audioQueueWaitUs: Long = 0L
    @Volatile var vadDoneNs: Long = 0L
    @Volatile var segmentQueueWaitUs: Long = 0L
    @Volatile var fbankUs: Long = 0L
    @Volatile var encoderUs: Long = 0L
    @Volatile var kwsUs: Long = 0L
    @Volatile var transducerUs: Long = 0L
    @Volatile var policyUs: Long = 0L
    @Volatile var triggerPath: String = "FINAL"
    @Volatile var triggerAcceptedNs: Long = 0L
    @Volatile var serviceBeginEditNs: Long = 0L
    @Volatile var soundtrackStartNs: Long = 0L
    @Volatile var audioFocusGrantedNs: Long = 0L
    @Volatile var playerPlayCalledNs: Long = 0L
    @Volatile var prewarmedPlayer: Boolean = false
    @Volatile var speakerRouteVerifiedNs: Long = 0L
    @Volatile var audioPositionAdvancingNs: Long = 0L
    @Volatile var firstVideoFrameNs: Long = 0L

    private val loggedAudio = AtomicBoolean(false)
    private val loggedVideo = AtomicBoolean(false)

    fun markTriggerAccepted() {
        triggerAcceptedNs = clockNs()
    }

    fun markServiceBeginEdit() {
        serviceBeginEditNs = clockNs()
    }

    fun markSoundtrackStart() {
        soundtrackStartNs = clockNs()
    }

    fun markAudioFocusGranted() {
        audioFocusGrantedNs = clockNs()
    }

    fun markPlayerPlayCalled(prewarmed: Boolean) {
        prewarmedPlayer = prewarmed
        playerPlayCalledNs = clockNs()
    }

    fun markSpeakerRouteVerified() {
        if (speakerRouteVerifiedNs == 0L) {
            speakerRouteVerifiedNs = clockNs()
            maybeLogAudioSummary()
        }
    }

    fun markAudioPositionAdvancing() {
        if (audioPositionAdvancingNs == 0L) {
            audioPositionAdvancingNs = clockNs()
            maybeLogAudioSummary()
        }
    }

    fun markFirstVideoFrame() {
        if (firstVideoFrameNs == 0L) {
            firstVideoFrameNs = clockNs()
            if (loggedVideo.compareAndSet(false, true)) {
                val base = referenceStartNs()
                if (base > 0L) {
                    runCatching {
                        Log.d(
                            TAG,
                            "video_first_frame total_ms=${deltaMs(base, firstVideoFrameNs)} " +
                                "from_trigger_ms=${deltaMs(triggerAcceptedNs, firstVideoFrameNs)}",
                        )
                    }
                }
            }
        }
    }

    private fun referenceStartNs(): Long = when {
        captureBlockNs > 0L -> captureBlockNs
        triggerAcceptedNs > 0L -> triggerAcceptedNs
        else -> serviceBeginEditNs
    }

    private fun maybeLogAudioSummary() {
        if (speakerRouteVerifiedNs == 0L || audioPositionAdvancingNs == 0L) return
        if (!loggedAudio.compareAndSet(false, true)) return
        val base = referenceStartNs()
        if (base <= 0L) return
        val audibleNs = maxOf(speakerRouteVerifiedNs, audioPositionAdvancingNs)
        runCatching {
            Log.d(
                TAG,
                "activation path=$triggerPath prewarm=$prewarmedPlayer " +
                    "q_us=$audioQueueWaitUs segq_us=$segmentQueueWaitUs " +
                    "fbank_us=$fbankUs enc_us=$encoderUs kws_us=$kwsUs tr_us=$transducerUs pol_us=$policyUs " +
                    "cap_to_trig_ms=${deltaMs(captureBlockNs, triggerAcceptedNs)} " +
                    "trig_to_svc_ms=${deltaMs(triggerAcceptedNs, serviceBeginEditNs)} " +
                    "svc_to_play_ms=${deltaMs(serviceBeginEditNs, playerPlayCalledNs)} " +
                    "play_to_route_ms=${deltaMs(playerPlayCalledNs, speakerRouteVerifiedNs)} " +
                    "play_to_adv_ms=${deltaMs(playerPlayCalledNs, audioPositionAdvancingNs)} " +
                    "total_to_unmuted_ms=${deltaMs(base, audibleNs)}",
            )
        }
    }

    private fun deltaMs(fromNs: Long, toNs: Long): Long =
        if (fromNs > 0L && toNs >= fromNs) (toNs - fromNs) / 1_000_000L else -1L

    private companion object {
        const val TAG = "EgoistLatency"
    }
}
