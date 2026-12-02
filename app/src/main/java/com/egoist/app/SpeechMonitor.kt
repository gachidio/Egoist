package com.egoist.app

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioRecordingConfiguration
import android.media.AudioTimestamp
import android.media.MediaRecorder
import android.os.Process
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.ZipInputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.tukaani.xz.XZInputStream

/**
 * Stateful production segment evaluator wrapping [ZipformerKwsEngine]:
 *  - Evaluates [SegmentKind.EARLY_ENDPOINT], [SegmentKind.MID_UTTERANCE], and [SegmentKind.FINAL]
 *    with exact monotonic sub-stage timing recorded into [ActivationLatencyTrace].
 *  - Skips redundant [SegmentKind.FINAL] decoding when [SegmentKind.EARLY_ENDPOINT] already
 *    classified the exact same speech as unmistakably unrelated negative speech.
 *  - Performs controlled interrupted-vowel recovery («не-е-е-ет») both within a single segment
 *    and across adjacent short-gap segments (<= 450 ms) without ever merging unrelated speech
 *    or repeated «не ... не ... не».
 */
internal class ProductionSegmentEvaluator(
    private val engine: ZipformerKwsEngine,
    private val profile: RecognitionProfile = RecognitionProfile.V50_RDEV,
) : SegmentEvaluator {
    private var clearlyNegativeUtteranceId: Long = -1L
    private var prevSpeechStart: Long = -1L
    private var prevSpeechEnd: Long = -1L
    private var prevTranscript: String = ""

    fun resetState() {
        clearlyNegativeUtteranceId = -1L
        prevSpeechStart = -1L
        prevSpeechEnd = -1L
        prevTranscript = ""
    }

    override fun evaluate(pcm: FloatArray): Boolean {
        return engine.evaluateSegment(pcm, profile, SegmentKind.FINAL)?.decision?.triggered == true
    }

    override fun evaluateSegment(segment: PendingSegment, trace: ActivationLatencyTrace?): Boolean {
        return when (segment.kind) {
            SegmentKind.MID_UTTERANCE -> {
                val ev = engine.evaluateSegment(segment.pcm, profile, SegmentKind.MID_UTTERANCE) ?: return false
                recordTimings(ev, trace, "MID_UTTERANCE")
                ev.decision.triggered
            }

            SegmentKind.EARLY_ENDPOINT -> {
                val ev = engine.evaluateSegment(segment.pcm, profile, SegmentKind.EARLY_ENDPOINT) ?: return false
                recordTimings(ev, trace, "EARLY_ENDPOINT")
                if (ev.decision.triggered) return true
                val words = RecognitionPolicy.tokenize(ev.transcript)
                val hasNePrefix = words.any { it.startsWith("не") }
                if (ev.kwsScore.maxProb < SKIP_FINAL_MAX_KWS && !hasNePrefix && words.size >= 2) {
                    clearlyNegativeUtteranceId = segment.utteranceId
                } else {
                    clearlyNegativeUtteranceId = -1L
                }
                false
            }

            SegmentKind.FINAL -> {
                if (segment.utteranceId > 0L &&
                    segment.utteranceId == clearlyNegativeUtteranceId &&
                    !segment.speechContinuedSinceEarly
                ) {
                    clearlyNegativeUtteranceId = -1L
                    prevSpeechStart = -1L
                    return false
                }
                clearlyNegativeUtteranceId = -1L

                val ev = engine.evaluateSegment(segment.pcm, profile, SegmentKind.FINAL) ?: return false
                recordTimings(ev, trace, "FINAL")
                if (ev.decision.triggered) return true

                // Controlled single-segment interrupted-vowel recovery («не-е-е-ет»).
                val recovered = engine.evaluateInterruptedRecovery(segment.pcm, ev.transcript)
                if (recovered != null) {
                    addTimings(recovered, trace)
                    if (recovered.decision.triggered) {
                        trace?.triggerPath = "FINAL_INTERRUPTED"
                        return true
                    }
                }

                // Adjacent short-gap context bridging (<= 450 ms) when previous segment was a short open prefix.
                val gapSamples = segment.speechStartSample - prevSpeechEnd
                if (prevSpeechStart >= 0L &&
                    gapSamples in 0L..MAX_BRIDGE_GAP_SAMPLES &&
                    RecognitionPolicy.looksLikeInterruptedPrefix(prevTranscript)
                ) {
                    val bridged = engine.sliceVadHistory(
                        fromSample = (prevSpeechStart - BRIDGE_PRE_SAMPLES).coerceAtLeast(0L),
                        toSample = segment.speechEndSample + BRIDGE_POST_SAMPLES,
                    )
                    if (bridged != null) {
                        try {
                            val bEv = engine.evaluateSegment(bridged, profile, SegmentKind.FINAL)
                            if (bEv != null) {
                                addTimings(bEv, trace)
                                if (bEv.decision.triggered) {
                                    trace?.triggerPath = "BRIDGED_FINAL"
                                    return true
                                }
                                val bRec = engine.evaluateInterruptedRecovery(bridged, bEv.transcript)
                                if (bRec != null) {
                                    addTimings(bRec, trace)
                                    if (bRec.decision.triggered) {
                                        trace?.triggerPath = "BRIDGED_INTERRUPTED"
                                        return true
                                    }
                                }
                            }
                        } finally {
                            bridged.fill(0f)
                        }
                    }
                }

                prevSpeechStart = segment.speechStartSample
                prevSpeechEnd = segment.speechEndSample
                prevTranscript = ev.transcript
                false
            }
        }
    }

    private fun recordTimings(ev: SegmentEvaluation, trace: ActivationLatencyTrace?, path: String) {
        if (trace == null) return
        trace.triggerPath = path
        trace.fbankUs = ev.fbankUs
        trace.encoderUs = ev.encoderUs
        trace.kwsUs = ev.kwsUs
        trace.transducerUs = ev.transducerUs
        trace.policyUs = ev.policyUs
    }

    private fun addTimings(ev: SegmentEvaluation, trace: ActivationLatencyTrace?) {
        if (trace == null) return
        trace.fbankUs += ev.fbankUs
        trace.encoderUs += ev.encoderUs
        trace.kwsUs += ev.kwsUs
        trace.transducerUs += ev.transducerUs
        trace.policyUs += ev.policyUs
    }

    private companion object {
        const val SKIP_FINAL_MAX_KWS = 0.08f
        const val MAX_BRIDGE_GAP_SAMPLES = 7_200L // 450 ms @ 16 kHz
        const val BRIDGE_PRE_SAMPLES = 5_120L     // 320 ms
        const val BRIDGE_POST_SAMPLES = 5_120L    // 320 ms
    }
}

/**
 * Production offline Russian «нет» speech monitor:
 *  - Atomically extracts `egoist-kws-ru-v1.zip.xz` into private app files (no network).
 *  - Runs NonBlockingAudioMonitor over Android AudioRecord (32 ms frames, 16 kHz / 48 kHz fallback)
 *    with explicit queue & HAL overrun detection and immediate non-blocking stop on trigger.
 *  - Reuses one initialized ZipformerKwsEngine across playback sessions under the validated
 *    `v50+rdev` policy with adaptive early endpointing, «не» veto, and interrupted-vowel recovery.
 */
internal class SpeechMonitor(
    private val context: Context,
    private val profile: RecognitionProfile = RecognitionProfile.V50_RDEV,
) {
    private val callbackScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val captureDispatcher = Executors.newSingleThreadExecutor { runnable ->
        Thread({
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO) }
            runnable.run()
        }, "Egoist Audio Capture").apply { isDaemon = true }
    }.asCoroutineDispatcher()
    private val pipeline = NonBlockingAudioMonitor(
        audioQueueCapacityBlocks = 160,
        segmentQueueCapacity = 6,
        halGapToleranceNs = 750_000_000L,
        captureDispatcher = captureDispatcher,
        monotonicClockNs = SystemClock::elapsedRealtimeNanos,
        onOverrun = { event ->
            Log.w(TAG, "capture_overrun kind=${event.kind} dropped=${event.droppedSamples} depth=${event.queueDepth}")
        },
    )
    private var engine: ZipformerKwsEngine? = null

    fun requestImmediateStop() {
        pipeline.invalidateActiveSession()
    }

    suspend fun listen(onReady: () -> Unit, onTrigger: (ActivationLatencyTrace) -> Unit) = withContext(Dispatchers.IO) {
        microphoneLock.withLock {
            val activeEngine = engine ?: loadEngine().also { engine = it }
            currentCoroutineContext().ensureActive()
            val segmentSeq = AtomicLong(0L)
            val evaluator = ProductionSegmentEvaluator(activeEngine, profile)
            try {
                pipeline.listenSession(
                    openSource = { AndroidAudioRecordSource(context) },
                    createSegmenter = { sampleRate, sessionEpoch ->
                        activeEngine.resetVad()
                        evaluator.resetState()
                        EngineVadSegmenter(
                            engine = activeEngine,
                            sampleRate = sampleRate,
                            sessionEpoch = sessionEpoch,
                            segmentSeq = segmentSeq,
                            onReset = evaluator::resetState,
                        )
                    },
                    evaluator = evaluator,
                    onReady = { callbackScope.launch { onReady() } },
                    onTrigger = { _, _ -> callbackScope.launch { onTrigger(ActivationLatencyTrace()) } },
                    onTriggerWithTrace = { _, _, trace -> callbackScope.launch { onTrigger(trace) } },
                )
            } catch (cancelled: CancellationException) {
                pipeline.invalidateActiveSession()
                throw cancelled
            }
        }
    }

    suspend fun close() {
        pipeline.invalidateActiveSession()
        callbackScope.cancel()
        microphoneLock.withLock {
            engine?.close()
            engine = null
        }
        runCatching { captureDispatcher.close() }
    }

    private suspend fun loadEngine(): ZipformerKwsEngine {
        val destination = File(context.filesDir, ZipformerKwsEngine.BUNDLE_NAME)
        if (!ZipformerKwsEngine.hasCompleteModel(destination)) {
            val staging = File(context.filesDir, "${ZipformerKwsEngine.BUNDLE_NAME}.extracting")
            if (staging.exists()) staging.deleteRecursively()
            check(staging.mkdirs()) { "Unable to create model staging directory" }
            try {
                context.assets.open("${ZipformerKwsEngine.BUNDLE_NAME}.zip.xz").buffered().use { compressed ->
                    ZipInputStream(XZInputStream(compressed, 16 * 1024).buffered()).use { zip ->
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val entry = zip.nextEntry ?: break
                            val relative = entry.name.removePrefix("${ZipformerKwsEngine.BUNDLE_NAME}/")
                            if (relative.isEmpty()) continue
                            val file = File(staging, relative).canonicalFile
                            require(file.toPath().startsWith(staging.canonicalFile.toPath()))
                            if (entry.isDirectory) {
                                file.mkdirs()
                            } else {
                                file.parentFile?.mkdirs()
                                file.outputStream().buffered().use { zip.copyTo(it) }
                            }
                        }
                    }
                }
                check(ZipformerKwsEngine.hasCompleteModel(staging)) { "Bundled recognition model is incomplete" }
                if (destination.exists()) destination.deleteRecursively()
                try {
                    Files.move(staging.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE)
                } catch (_: IOException) {
                    Files.move(staging.toPath(), destination.toPath(), StandardCopyOption.REPLACE_EXISTING)
                }
            } finally {
                if (staging.exists()) staging.deleteRecursively()
            }
        }
        // Clean up legacy unpacked Vosk model directory from earlier app versions once new model is ready.
        runCatching {
            val legacyVosk = File(context.filesDir, LEGACY_VOSK_DIR)
            if (legacyVosk.exists()) legacyVosk.deleteRecursively()
        }
        return ZipformerKwsEngine(
            modelDir = destination,
            numThreads = ZipformerKwsEngine.recommendedEncoderThreads(),
            enableLowLatencyProbes = true,
        )
    }

    private class EngineVadSegmenter(
        private val engine: ZipformerKwsEngine,
        private val sampleRate: Int,
        private val sessionEpoch: Long,
        private val segmentSeq: AtomicLong,
        private val onReset: () -> Unit,
    ) : VadSegmenter {
        private val resampler = if (sampleRate == 48_000) Resampler48To16() else null

        override fun onDiscontinuity(atSampleOffset: Long) {
            resampler?.reset()
            engine.resetVad()
            onReset()
        }

        override fun process(block: AudioBlock): List<PendingSegment> {
            val beforeNs = SystemClock.elapsedRealtimeNanos()
            val queueWaitUs = ((beforeNs - block.captureMonotonicNs) / 1_000L).coerceAtLeast(0L)
            val pcm16k = if (resampler != null) {
                resampler.process(block.samples, block.length)
            } else {
                FloatArray(block.length) { i -> block.samples[i] / 32768f }
            }
            val segments = try {
                engine.acceptVad(pcm16k)
            } finally {
                pcm16k.fill(0f)
            }
            if (segments.isEmpty()) return emptyList()
            val vadDoneNs = SystemClock.elapsedRealtimeNanos()
            val out = ArrayList<PendingSegment>(segments.size)
            for (seg in segments) {
                out.add(
                    PendingSegment(
                        sessionEpoch = sessionEpoch,
                        sequence = segmentSeq.incrementAndGet(),
                        audioTimeMs = seg.emitMs,
                        pcm = seg.pcm,
                        kind = seg.kind,
                        utteranceId = seg.utteranceId,
                        speechStartSample = seg.speechStartSample,
                        speechEndSample = seg.speechEndSample,
                        speechContinuedSinceEarly = seg.speechContinuedSinceEarly,
                        captureMonotonicNs = block.captureMonotonicNs,
                        vadDoneMonotonicNs = vadDoneNs,
                        audioQueueWaitUs = queueWaitUs,
                    )
                )
            }
            return out
        }

        override fun closeAndZero() {
            resampler?.reset()
            engine.resetVad()
            onReset()
        }
    }

    @SuppressLint("MissingPermission") // Checked by MainActivity and EgoistService before activation.
    private class AndroidAudioRecordSource(private val context: Context) : AudioFrameSource {
        private val recorder: AudioRecord = openRecorder()
        override val sampleRate: Int = recorder.sampleRate
        override val blockSamples: Int = sampleRate * BLOCK_MS / 1000
        private val bufferCapacityFrames: Long = recorder.bufferSizeInFrames.toLong().coerceAtLeast(sampleRate.toLong())
        private val recorderLock = Any()
        private val silenced = AtomicBoolean(false)
        private val stopRequested = AtomicBoolean(false)
        private val closed = AtomicBoolean(false)
        private val timestamp = AudioTimestamp()
        private var totalReadFrames: Long = 0L
        private var baselineDeltaFrames: Long? = null
        private var readCalls: Int = 0
        private var started = false

        private val callback = object : AudioManager.AudioRecordingCallback() {
            override fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>) {
                val active = synchronized(recorderLock) {
                    if (closed.get()) null else runCatching { recorder.activeRecordingConfiguration }.getOrNull()
                }
                active?.let { cfg ->
                    if (cfg.isClientSilenced && silenced.compareAndSet(false, true)) {
                        Log.w(TAG, "stage=capture_silenced")
                    } else if (!cfg.isClientSilenced) {
                        silenced.set(false)
                    }
                }
            }
        }

        init {
            try {
                recorder.registerAudioRecordingCallback(context.mainExecutor, callback)
                recorder.startRecording()
                if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    throw IOException("AudioRecord failed to start")
                }
                started = true
                Log.i(TAG, "stage=capture_start rate=$sampleRate block=$blockSamples buf_frames=$bufferCapacityFrames")
            } catch (error: Throwable) {
                close()
                throw error
            }
        }

        override fun requestStop() {
            if (!stopRequested.compareAndSet(false, true)) return
            synchronized(recorderLock) {
                if (started && !closed.get()) {
                    runCatching { recorder.stop() }
                }
            }
        }

        override fun read(buffer: ShortArray, halDroppedFramesOut: LongArray?): Int {
            if (stopRequested.get()) return 0
            if (silenced.get()) throw IOException("Microphone silenced")
            val count = recorder.read(buffer, 0, buffer.size, AudioRecord.READ_BLOCKING)
            if (stopRequested.get()) return 0
            if (count <= 0 || silenced.get()) throw IOException("Microphone unavailable")
            if (readCalls == 0 && recorder.activeRecordingConfiguration?.isClientSilenced == true) {
                throw IOException("Microphone silenced")
            }
            totalReadFrames += count
            readCalls++
            // Only flag a genuine HAL overrun when unread frames exceed the full AudioRecord kernel buffer;
            // normal background/screen-off scheduling jitter inside the 1-second kernel buffer loses 0 samples.
            if (halDroppedFramesOut != null && readCalls % HAL_CHECK_EVERY_READS == 0) {
                if (recorder.getTimestamp(timestamp, AudioTimestamp.TIMEBASE_MONOTONIC) == AudioRecord.SUCCESS) {
                    val delta = timestamp.framePosition - totalReadFrames
                    val base = baselineDeltaFrames
                    if (base == null || delta < base) {
                        baselineDeltaFrames = delta
                    } else if (delta - base > bufferCapacityFrames) {
                        halDroppedFramesOut[0] = delta - base
                        baselineDeltaFrames = delta
                    }
                }
            }
            return count
        }

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            stopRequested.set(true)
            synchronized(recorderLock) {
                runCatching { recorder.unregisterAudioRecordingCallback(callback) }
                if (started) runCatching { recorder.stop() }
                runCatching { recorder.release() }
            }
            Log.i(TAG, "stage=capture_closed reads=$readCalls")
        }

        companion object {
            // 32 ms = 512 samples @ 16 kHz (1:1 aligned with Silero VAD window, zero partial-window lag).
            private const val BLOCK_MS = 32
            private const val HAL_CHECK_EVERY_READS = 16 // ~512 ms

            @SuppressLint("MissingPermission")
            private fun openRecorder(): AudioRecord {
                for (rate in listOf(16_000, 48_000)) {
                    val channels = AudioFormat.CHANNEL_IN_MONO
                    val encoding = AudioFormat.ENCODING_PCM_16BIT
                    val min = AudioRecord.getMinBufferSize(rate, channels, encoding)
                    if (min <= 0) continue
                    val rec = try {
                        AudioRecord.Builder()
                            .setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
                            .setAudioFormat(
                                AudioFormat.Builder()
                                    .setEncoding(encoding)
                                    .setSampleRate(rate)
                                    .setChannelMask(channels)
                                    .build()
                            )
                            .setBufferSizeInBytes(maxOf(min, rate * Short.SIZE_BYTES))
                            .build()
                    } catch (_: IllegalArgumentException) {
                        continue
                    } catch (_: UnsupportedOperationException) {
                        continue
                    }
                    if (rec.state == AudioRecord.STATE_INITIALIZED) return rec
                    rec.release()
                }
                throw IOException("Unsupported microphone format")
            }
        }
    }

    private companion object {
        const val TAG = "EgoistSpeech"
        const val LEGACY_VOSK_DIR = "vosk-model-small-ru-0.22"
        val microphoneLock = Mutex()
    }
}
