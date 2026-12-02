package com.egoist.app

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.nio.FloatBuffer
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

internal enum class SegmentKind {
    FINAL,
    EARLY_ENDPOINT,
    MID_UTTERANCE,
}

internal data class VadSegment(
    val pcm: FloatArray,
    val startSample: Long,
    val endSample: Long,
    val emitSample: Long,
    val kind: SegmentKind = SegmentKind.FINAL,
    val speechStartSample: Long = startSample,
    val speechEndSample: Long = endSample,
    val utteranceId: Long = 0L,
    val speechContinuedSinceEarly: Boolean = true,
) {
    val startMs: Long get() = startSample * 1000L / QuietTolerantVad.SAMPLE_RATE
    val endMs: Long get() = endSample * 1000L / QuietTolerantVad.SAMPLE_RATE
    val emitMs: Long get() = emitSample * 1000L / QuietTolerantVad.SAMPLE_RATE
}

/**
 * Strictly causal Quiet-Tolerant Silero VAD v4 (16 kHz, 512-sample = 32 ms window).
 *
 * Mirrors the validated Phase 2 segmentation exact-to-the-sample, and in production low-latency
 * mode ([enableLowLatencyProbes] = true) adds two non-destructive adaptive probes:
 *  - [SegmentKind.EARLY_ENDPOINT]: emitted after 128 ms of post-speech drop (prob < 0.15)
 *    without resetting VAD state, slashing post-word latency while preserving the full 300 ms
 *    final endpoint for soft/prolonged/interrupted utterances.
 *  - [SegmentKind.MID_UTTERANCE]: periodic probe during continuous speech (>= 640 ms) so
 *    completed in-sentence «нет» can activate before a multi-second sentence finishes.
 */
internal class QuietTolerantVad(
    private val env: OrtEnvironment,
    private val session: OrtSession,
    private val threshold: Float = 0.22f,
    private val minSpeechSamples: Int = 1_280,  // 80 ms
    private val minSilenceSamples: Int = 4_800, // 300 ms
    private val maxSpeechSamples: Int = 44_800, // 2.8 s
    private val preSamples: Int = 5_120,        // 320 ms
    private val postSamples: Int = 5_120,       // 320 ms
    private val rmsThreshold: Float = 0.004f,
    private val enableLowLatencyProbes: Boolean = false,
    private val earlySilenceSamples: Int = 2_048, // 128 ms
    private val earlyNegThreshold: Float = 0.15f,
) {
    private val negThreshold = max(threshold - 0.15f, 0.01f)
    private val hardMaxSpeechSamples = maxSpeechSamples + 2 * SAMPLE_RATE

    // 12-second rolling ring buffer of original undistorted 16 kHz float PCM.
    private val ring = FloatArray(HISTORY_SAMPLES)
    private var totalSamples: Long = 0L

    // Pending partial 512-sample window accumulator.
    private val windowBuf = FloatArray(WINDOW)
    private var windowFill = 0

    // Silero LSTM state [2, 1, 64] flattened (128 floats each).
    private val stateH = FloatArray(STATE_SIZE)
    private val stateC = FloatArray(STATE_SIZE)
    private val vadProbe = FloatArray(WINDOW)
    private var agcEnvelope = INITIAL_AGC_ENV

    // Schmitt trigger state.
    private var triggered = false
    private var candidateStart = -1L
    private var speechStart = 0L
    private var tempEnd = -1L
    private var earlyTempEnd = -1L
    private var earlyProbed = false
    private var speechContinuedSinceEarly = true
    private var lastMidProbeSample = 0L
    private var utteranceId = 0L

    private data class PendingSplit(val spStart: Long, val spEnd: Long, val readyAt: Long, val uttId: Long)
    private val pendingMaxSplits = ArrayDeque<PendingSplit>()

    fun reset() {
        ring.fill(0f)
        windowBuf.fill(0f)
        vadProbe.fill(0f)
        stateH.fill(0f)
        stateC.fill(0f)
        totalSamples = 0L
        windowFill = 0
        agcEnvelope = INITIAL_AGC_ENV
        triggered = false
        candidateStart = -1L
        speechStart = 0L
        tempEnd = -1L
        earlyTempEnd = -1L
        earlyProbed = false
        speechContinuedSinceEarly = true
        lastMidProbeSample = 0L
        utteranceId = 0L
        pendingMaxSplits.clear()
    }

    /**
     * Feeds 16 kHz mono float PCM in [-1, 1] and returns any newly completed speech segments.
     * Optional [probsOut] records per-512-window Silero probabilities for numerical parity testing.
     */
    fun accept(samples: FloatArray, length: Int = samples.size, probsOut: MutableList<Float>? = null): List<VadSegment> {
        if (length <= 0) return emptyList()
        val emitted = mutableListOf<VadSegment>()
        var offset = 0
        while (offset < length) {
            val need = WINDOW - windowFill
            val take = min(need, length - offset)
            samples.copyInto(windowBuf, windowFill, offset, offset + take)
            windowFill += take
            offset += take
            if (windowFill == WINDOW) {
                val blockStart = totalSamples
                writeRing(windowBuf, WINDOW)
                totalSamples += WINDOW
                windowFill = 0
                processWindow(blockStart, emitted, probsOut)
            }
        }
        return emitted
    }

    /**
     * Flushes any pending max-speech splits (used in offline file parity evaluation only).
     */
    fun flushPending(): List<VadSegment> {
        if (pendingMaxSplits.isEmpty()) return emptyList()
        val emitted = mutableListOf<VadSegment>()
        while (pendingMaxSplits.isNotEmpty()) {
            val ps = pendingMaxSplits.removeFirst()
            sliceCausal(ps.spStart, ps.spEnd, totalSamples, SegmentKind.FINAL, ps.uttId, true)?.let(emitted::add)
        }
        return emitted
    }

    /**
     * Slices raw undistorted PCM from the 12-second ring history for short-gap context bridging.
     */
    fun sliceHistory(fromSample: Long, toSample: Long): FloatArray? {
        val oldestAvail = max(0L, totalSamples - HISTORY_SAMPLES)
        val s0 = max(oldestAvail, max(0L, fromSample))
        val s1 = min(totalSamples, toSample)
        val len = (s1 - s0).toInt()
        if (len < MIN_DECODE_SAMPLES) return null
        val pcm = FloatArray(len)
        val ringStart = (s0 % HISTORY_SAMPLES).toInt()
        val first = min(len, HISTORY_SAMPLES - ringStart)
        ring.copyInto(pcm, 0, ringStart, ringStart + first)
        if (first < len) {
            ring.copyInto(pcm, first, 0, len - first)
        }
        return pcm
    }

    private fun processWindow(blockStart: Long, out: MutableList<VadSegment>, probsOut: MutableList<Float>?) {
        val prob = stepSilero(windowBuf)
        probsOut?.add(prob)
        val curEnd = blockStart + WINDOW

        // Flush pending max_speech splits once their real 320 ms post-context has arrived.
        while (pendingMaxSplits.isNotEmpty() && curEnd >= pendingMaxSplits.first().readyAt) {
            val ps = pendingMaxSplits.removeFirst()
            sliceCausal(ps.spStart, ps.spEnd, curEnd, SegmentKind.FINAL, ps.uttId, true)?.let(out::add)
        }

        if (!triggered) {
            if (prob >= threshold) {
                if (candidateStart < 0L) candidateStart = blockStart
                if (curEnd - candidateStart >= minSpeechSamples) {
                    triggered = true
                    speechStart = max(0L, candidateStart - WINDOW / 2)
                    tempEnd = -1L
                    earlyTempEnd = -1L
                    earlyProbed = false
                    speechContinuedSinceEarly = true
                    lastMidProbeSample = speechStart
                    utteranceId++
                }
            } else {
                candidateStart = -1L
            }
        } else {
            val overMax = (curEnd - speechStart) >= maxSpeechSamples
            val effThr = if (overMax) 0.90f else threshold
            val effNeg = if (overMax) 0.75f else negThreshold
            val effSil = if (overMax) minSilenceSamples / 3 else minSilenceSamples

            if (prob >= effThr) {
                tempEnd = -1L
                earlyTempEnd = -1L
                if (earlyProbed) speechContinuedSinceEarly = true
            } else {
                if (enableLowLatencyProbes && !overMax && prob < earlyNegThreshold) {
                    if (earlyTempEnd < 0L) earlyTempEnd = curEnd
                    if (!earlyProbed && curEnd - earlyTempEnd >= earlySilenceSamples) {
                        earlyProbed = true
                        speechContinuedSinceEarly = false
                        val earlySpEnd = curEnd - earlySilenceSamples
                        sliceCausal(
                            spStart = speechStart,
                            spEnd = max(speechStart + WINDOW, earlySpEnd),
                            availPos = curEnd,
                            kind = SegmentKind.EARLY_ENDPOINT,
                            uttId = utteranceId,
                            continuedSinceEarly = false,
                        )?.let(out::add)
                    }
                }

                if (prob < effNeg) {
                    if (tempEnd < 0L) tempEnd = curEnd
                    if (curEnd - tempEnd >= effSil) {
                        val spEnd = curEnd - effSil
                        if (spEnd > speechStart) {
                            if (overMax) {
                                pendingMaxSplits.addLast(PendingSplit(speechStart, spEnd, spEnd + postSamples, utteranceId))
                            } else {
                                sliceCausal(
                                    spStart = speechStart,
                                    spEnd = spEnd,
                                    availPos = curEnd,
                                    kind = SegmentKind.FINAL,
                                    uttId = utteranceId,
                                    continuedSinceEarly = !earlyProbed || speechContinuedSinceEarly,
                                )?.let(out::add)
                            }
                        }
                        triggered = false
                        candidateStart = -1L
                        tempEnd = -1L
                        earlyTempEnd = -1L
                        earlyProbed = false
                        speechContinuedSinceEarly = true
                        return
                    }
                }
            }

            // Periodic mid-utterance probe for low-latency contextual detection inside longer sentences.
            if (enableLowLatencyProbes &&
                curEnd - speechStart >= MID_PROBE_MIN_SPEECH_SAMPLES &&
                curEnd - lastMidProbeSample >= MID_PROBE_INTERVAL_SAMPLES &&
                prob >= earlyNegThreshold
            ) {
                lastMidProbeSample = curEnd
                sliceCausal(
                    spStart = speechStart,
                    spEnd = curEnd,
                    availPos = curEnd,
                    kind = SegmentKind.MID_UTTERANCE,
                    uttId = utteranceId,
                    continuedSinceEarly = true,
                )?.let(out::add)
            }

            if (curEnd - speechStart >= hardMaxSpeechSamples) {
                pendingMaxSplits.addLast(PendingSplit(speechStart, curEnd, curEnd + postSamples, utteranceId))
                speechStart = curEnd
                tempEnd = -1L
                earlyTempEnd = -1L
                earlyProbed = false
                speechContinuedSinceEarly = true
                lastMidProbeSample = curEnd
                utteranceId++
            }
        }
    }

    private fun stepSilero(blk: FloatArray): Float {
        var power = 0.0
        for (i in 0 until WINDOW) {
            val v = blk[i].toDouble()
            power += v * v
        }
        val rms = sqrt(power / WINDOW).toFloat()
        val gain = if (rms > rmsThreshold) {
            agcEnvelope = 0.92f * agcEnvelope + 0.08f * rms
            (0.06f / max(agcEnvelope, 0.005f)).coerceIn(1f, 10f)
        } else {
            1f
        }
        for (i in 0 until WINDOW) {
            vadProbe[i] = (blk[i] * gain).coerceIn(-1f, 1f)
        }

        val xTensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(vadProbe), X_SHAPE)
        val hTensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(stateH), HC_SHAPE)
        val cTensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(stateC), HC_SHAPE)
        try {
            session.run(mapOf("x" to xTensor, "h" to hTensor, "c" to cTensor)).use { result ->
                val probArr = (result[0].value as Array<FloatArray>)[0][0]
                copy3dToFlat(result[1].value as Array<Array<FloatArray>>, stateH)
                copy3dToFlat(result[2].value as Array<Array<FloatArray>>, stateC)
                return probArr
            }
        } finally {
            xTensor.close()
            hTensor.close()
            cTensor.close()
        }
    }

    private fun writeRing(src: FloatArray, count: Int) {
        val start = (totalSamples % HISTORY_SAMPLES).toInt()
        val first = min(count, HISTORY_SAMPLES - start)
        src.copyInto(ring, start, 0, first)
        if (first < count) {
            src.copyInto(ring, 0, first, count)
        }
    }

    private fun sliceCausal(
        spStart: Long,
        spEnd: Long,
        availPos: Long,
        kind: SegmentKind,
        uttId: Long,
        continuedSinceEarly: Boolean,
        extraTailSamples: Int = 0,
    ): VadSegment? {
        val oldestAvail = max(0L, totalSamples - HISTORY_SAMPLES)
        val s0 = max(oldestAvail, max(0L, spStart - preSamples))
        val s1 = min(availPos, min(totalSamples, spEnd + postSamples))
        val len = (s1 - s0).toInt()
        if (len < MIN_DECODE_SAMPLES) return null
        val pcm = FloatArray(len + extraTailSamples)
        val ringStart = (s0 % HISTORY_SAMPLES).toInt()
        val first = min(len, HISTORY_SAMPLES - ringStart)
        ring.copyInto(pcm, 0, ringStart, ringStart + first)
        if (first < len) {
            ring.copyInto(pcm, first, 0, len - first)
        }
        return VadSegment(
            pcm = pcm,
            startSample = s0,
            endSample = s1,
            emitSample = availPos,
            kind = kind,
            speechStartSample = spStart,
            speechEndSample = spEnd,
            utteranceId = uttId,
            speechContinuedSinceEarly = continuedSinceEarly,
        )
    }

    private fun copy3dToFlat(src: Array<Array<FloatArray>>, dst: FloatArray) {
        var idx = 0
        for (i in src.indices) {
            val mid = src[i]
            for (j in mid.indices) {
                val row = mid[j]
                row.copyInto(dst, idx)
                idx += row.size
            }
        }
    }

    companion object {
        const val SAMPLE_RATE = 16_000
        const val WINDOW = 512
        const val MIN_DECODE_SAMPLES = 2_240 // 140 ms @ 16 kHz
        private const val HISTORY_SAMPLES = SAMPLE_RATE * 12 // 12 s ring history
        private const val MID_PROBE_MIN_SPEECH_SAMPLES = 10_240L // 640 ms
        private const val MID_PROBE_INTERVAL_SAMPLES = 7_680L    // 480 ms
        private const val STATE_SIZE = 2 * 1 * 64
        private const val INITIAL_AGC_ENV = 0.02f
        private val X_SHAPE = longArrayOf(1, WINDOW.toLong())
        private val HC_SHAPE = longArrayOf(2, 1, 64)
    }
}
