package com.egoist.app

import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal data class OverrunEvent(
    val sessionEpoch: Long,
    val kind: Kind,
    val atSampleOffset: Long,
    val droppedSamples: Long,
    val queueDepth: Int,
) {
    enum class Kind { QUEUE_OVERFLOW, HAL_TIMESTAMP_GAP, SEGMENT_QUEUE_OVERFLOW }
}

internal data class CaptureTelemetry(
    val sessionEpoch: Long,
    val capturedBlocks: Long,
    val processedBlocks: Long,
    val queueOverruns: Long,
    val halGaps: Long,
    val segmentOverruns: Long,
    val droppedSamples: Long,
    val maxQueueDepth: Int,
    val maxBacklogMs: Long,
    val maxCaptureToVadLagMs: Long,
    val maxVadUs: Long,
    val segmentsQueued: Long,
    val segmentsEvaluated: Long,
    val maxSegmentInferUs: Long,
    val staleTriggersDiscarded: Long,
)

internal class AudioBlock(
    val sessionEpoch: Long,
    val sequence: Long,
    val sampleOffset: Long,
    val captureMonotonicNs: Long,
    val discontinuityBefore: Boolean,
    val samples: ShortArray,
    val length: Int,
) {
    fun zero() {
        samples.fill(0)
    }
}

internal class PendingSegment(
    val sessionEpoch: Long,
    val sequence: Long,
    val audioTimeMs: Long,
    val pcm: FloatArray,
    val kind: SegmentKind = SegmentKind.FINAL,
    val utteranceId: Long = 0L,
    val speechStartSample: Long = 0L,
    val speechEndSample: Long = 0L,
    val speechContinuedSinceEarly: Boolean = true,
    val captureMonotonicNs: Long = 0L,
    val vadDoneMonotonicNs: Long = 0L,
    val audioQueueWaitUs: Long = 0L,
    var enqueuedMonotonicNs: Long = 0L,
) {
    val droppableProbe: Boolean get() = kind == SegmentKind.MID_UTTERANCE

    fun zero() {
        pcm.fill(0f)
    }
}

internal interface AudioFrameSource : AutoCloseable {
    val sampleRate: Int
    val blockSamples: Int

    /**
     * Reads up to [buffer].size samples.
     * Returns >0 on data, 0 on clean EOF (tests), or throws [IOException] on hardware/permission error.
     */
    @Throws(IOException::class)
    fun read(buffer: ShortArray, halDroppedFramesOut: LongArray? = null): Int

    /**
     * Best-effort asynchronous unblock for blocking HAL reads on trigger or cancellation.
     */
    fun requestStop() {}
}

internal interface VadSegmenter {
    fun onDiscontinuity(atSampleOffset: Long)
    fun process(block: AudioBlock): List<PendingSegment>
    fun closeAndZero()
}

internal interface SegmentEvaluator {
    /**
     * Evaluates a 16 kHz float PCM segment (typically running native ONNX inference).
     * Must be thread-safe against [AutoCloseable.close].
     */
    fun evaluate(pcm: FloatArray): Boolean

    fun evaluateSegment(segment: PendingSegment, trace: ActivationLatencyTrace? = null): Boolean =
        evaluate(segment.pcm)
}

/**
 * Bounded, pre-allocated ring queue decoupling real-time audio capture from VAD & inference.
 * Producer ([offer]) never waits on downstream work. Overflow drops oldest block, zeroes its PCM,
 * records explicit counters, and flags [AudioBlock.discontinuityBefore] on the next block.
 */
internal class BoundedAudioQueue(
    val capacityBlocks: Int,
    private val sampleRate: Int,
    private val blockSamples: Int,
    private val halGapToleranceNs: Long = 120_000_000L,
    private val onOverrun: ((OverrunEvent) -> Unit)? = null,
) {
    init {
        require(capacityBlocks >= 2) { "capacityBlocks must be >= 2" }
        require(sampleRate > 0 && blockSamples > 0)
    }

    private val lock = ReentrantLock()
    private val notEmpty = lock.newCondition()
    private val slots = arrayOfNulls<AudioBlock>(capacityBlocks)
    private var head = 0
    private var tail = 0
    private var count = 0
    private var closed = false
    private var pendingDiscontinuity = false
    private var lastCaptureNs = -1L

    private val nominalBlockNs = blockSamples.toLong() * 1_000_000_000L / sampleRate

    var capturedBlocks: Long = 0L; private set
    var queueOverruns: Long = 0L; private set
    var halGaps: Long = 0L; private set
    var droppedSamples: Long = 0L; private set
    var maxQueueDepth: Int = 0; private set
    var maxBacklogMs: Long = 0L; private set

    fun offer(
        sessionEpoch: Long,
        sourceBuffer: ShortArray,
        length: Int,
        sampleOffset: Long,
        captureMonotonicNs: Long,
        halReportedDroppedSamples: Long = 0L,
    ): Boolean {
        if (length <= 0) return false
        var overrunEvent: OverrunEvent? = null
        var halEvent: OverrunEvent? = null
        val accepted = lock.withLock {
            if (closed) return@withLock false
            var discontinuity = pendingDiscontinuity
            pendingDiscontinuity = false

            val wallDeltaNs = if (lastCaptureNs >= 0L) captureMonotonicNs - lastCaptureNs else nominalBlockNs
            val wallGapSamples = if (wallDeltaNs > nominalBlockNs + halGapToleranceNs) {
                ((wallDeltaNs - nominalBlockNs) * sampleRate / 1_000_000_000L).coerceAtLeast(1L)
            } else 0L
            val halDrop = maxOf(halReportedDroppedSamples, wallGapSamples)
            if (halDrop > 0L) {
                halGaps++
                droppedSamples += halDrop
                discontinuity = true
                halEvent = OverrunEvent(
                    sessionEpoch = sessionEpoch,
                    kind = OverrunEvent.Kind.HAL_TIMESTAMP_GAP,
                    atSampleOffset = sampleOffset,
                    droppedSamples = halDrop,
                    queueDepth = count,
                )
            }
            lastCaptureNs = captureMonotonicNs

            if (count == capacityBlocks) {
                val evicted = slots[head]
                slots[head] = null
                head = (head + 1) % capacityBlocks
                count--
                val evictedSamples = evicted?.length?.toLong() ?: blockSamples.toLong()
                evicted?.zero()
                queueOverruns++
                droppedSamples += evictedSamples
                val nextHead = slots[head]
                if (nextHead != null) {
                    slots[head] = AudioBlock(
                        sessionEpoch = nextHead.sessionEpoch,
                        sequence = nextHead.sequence,
                        sampleOffset = nextHead.sampleOffset,
                        captureMonotonicNs = nextHead.captureMonotonicNs,
                        discontinuityBefore = true,
                        samples = nextHead.samples,
                        length = nextHead.length,
                    )
                } else {
                    pendingDiscontinuity = true
                }
                overrunEvent = OverrunEvent(
                    sessionEpoch = sessionEpoch,
                    kind = OverrunEvent.Kind.QUEUE_OVERFLOW,
                    atSampleOffset = sampleOffset,
                    droppedSamples = evictedSamples,
                    queueDepth = capacityBlocks,
                )
            }

            val copy = sourceBuffer.copyOf(length)
            val seq = capturedBlocks++
            slots[tail] = AudioBlock(
                sessionEpoch = sessionEpoch,
                sequence = seq,
                sampleOffset = sampleOffset,
                captureMonotonicNs = captureMonotonicNs,
                discontinuityBefore = discontinuity,
                samples = copy,
                length = length,
            )
            tail = (tail + 1) % capacityBlocks
            count++
            if (count > maxQueueDepth) maxQueueDepth = count
            val backlogMs = count.toLong() * blockSamples * 1000L / sampleRate
            if (backlogMs > maxBacklogMs) maxBacklogMs = backlogMs
            notEmpty.signal()
            true
        }
        halEvent?.let { onOverrun?.invoke(it) }
        overrunEvent?.let { onOverrun?.invoke(it) }
        return accepted
    }

    fun takeBlocking(): AudioBlock? = lock.withLock {
        while (count == 0 && !closed) {
            notEmpty.await()
        }
        if (count == 0) return@withLock null
        val item = slots[head]
        slots[head] = null
        head = (head + 1) % capacityBlocks
        count--
        item
    }

    fun finishInput() = lock.withLock {
        closed = true
        notEmpty.signalAll()
    }

    fun closeAndZero() = lock.withLock {
        closed = true
        for (i in slots.indices) {
            slots[i]?.zero()
            slots[i] = null
        }
        head = 0
        tail = 0
        count = 0
        notEmpty.signalAll()
    }
}

/**
 * Bounded FIFO queue of speech segments awaiting neural encoder+KWS+transducer evaluation.
 *
 * Preserves chronological order so a newer speech segment NEVER cancels an earlier valid
 * keyword detection within the same listening session. Only under sustained extreme overload
 * (> [capacity] queued segments) does it drop the oldest unstarted segment with explicit
 * overrun accounting and immediate PCM zeroing.
 */
internal class BoundedSegmentQueue(
    val capacity: Int = 4,
    private val onOverrun: ((OverrunEvent) -> Unit)? = null,
) {
    init {
        require(capacity >= 1)
    }

    private val lock = ReentrantLock()
    private val notEmpty = lock.newCondition()
    private val deque = ArrayDeque<PendingSegment>(capacity)
    private var closed = false

    var queuedCount: Long = 0L; private set
    var overrunCount: Long = 0L; private set
    var droppedSamples: Long = 0L; private set

    fun offer(segment: PendingSegment): Boolean {
        var event: OverrunEvent? = null
        val ok = lock.withLock {
            if (closed) {
                segment.zero()
                return@withLock false
            }
            // Drop opportunistic mid-utterance probes if the inference worker already has queued work.
            if (segment.droppableProbe && deque.isNotEmpty()) {
                segment.zero()
                return@withLock false
            }
            if (deque.size >= capacity) {
                val oldest = deque.removeFirst()
                val dropped = oldest.pcm.size.toLong()
                oldest.zero()
                overrunCount++
                droppedSamples += dropped
                event = OverrunEvent(
                    sessionEpoch = segment.sessionEpoch,
                    kind = OverrunEvent.Kind.SEGMENT_QUEUE_OVERFLOW,
                    atSampleOffset = segment.audioTimeMs * 16L,
                    droppedSamples = dropped,
                    queueDepth = capacity,
                )
            }
            deque.addLast(segment)
            queuedCount++
            notEmpty.signal()
            true
        }
        event?.let { onOverrun?.invoke(it) }
        return ok
    }

    fun takeBlocking(): PendingSegment? = lock.withLock {
        while (deque.isEmpty() && !closed) {
            notEmpty.await()
        }
        if (deque.isEmpty()) return@withLock null
        deque.removeFirst()
    }

    fun finishInput() = lock.withLock {
        closed = true
        notEmpty.signalAll()
    }

    fun closeAndZero() = lock.withLock {
        closed = true
        while (deque.isNotEmpty()) {
            deque.removeFirst().zero()
        }
        notEmpty.signalAll()
    }
}

/**
 * Three-stage non-blocking capture and recognition coordinator:
 *  Stage 1 (Capture): `AudioRecord` -> `BoundedAudioQueue` (never blocked by VAD or ONNX).
 *  Stage 2 (VAD):     `BoundedAudioQueue` -> `VadSegmenter` -> FIFO `BoundedSegmentQueue`.
 *  Stage 3 (Infer):   `BoundedSegmentQueue` -> `SegmentEvaluator` (native ONNX), strictly epoch-gated
 *                     BOTH before and after JNI execution so stale native results can never activate
 *                     a later session.
 */
internal class NonBlockingAudioMonitor(
    private val audioQueueCapacityBlocks: Int = 160,
    private val segmentQueueCapacity: Int = 6,
    private val halGapToleranceNs: Long = 750_000_000L,
    private val captureDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val vadDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val inferDispatcher: CoroutineDispatcher = Dispatchers.Default.limitedParallelism(1),
    private val monotonicClockNs: () -> Long = System::nanoTime,
    private val onOverrun: ((OverrunEvent) -> Unit)? = null,
) {
    private val activeEpoch = AtomicLong(0L)
    private val lifecycleMutex = Mutex()
    @Volatile
    private var activeSource: AudioFrameSource? = null

    @Volatile
    private var lastTelemetry: CaptureTelemetry? = null

    @Volatile
    private var lastTriggerTrace: ActivationLatencyTrace? = null

    fun latestTelemetry(): CaptureTelemetry? = lastTelemetry

    fun latestTriggerTrace(): ActivationLatencyTrace? = lastTriggerTrace

    fun invalidateActiveSession() {
        activeEpoch.incrementAndGet()
        runCatching { activeSource?.requestStop() }
    }

    suspend fun listenSession(
        openSource: () -> AudioFrameSource,
        createSegmenter: (sampleRate: Int, sessionEpoch: Long) -> VadSegmenter,
        evaluator: SegmentEvaluator,
        onReady: () -> Unit,
        onTrigger: (sessionEpoch: Long, audioTimeMs: Long) -> Unit,
        onTriggerWithTrace: ((sessionEpoch: Long, audioTimeMs: Long, trace: ActivationLatencyTrace) -> Unit)? = null,
    ): CaptureTelemetry = lifecycleMutex.withLock {
        val epoch = activeEpoch.incrementAndGet()
        val source = openSource()
        activeSource = source
        val sampleRate = source.sampleRate
        val blockSamples = source.blockSamples
        val audioQueue = BoundedAudioQueue(
            capacityBlocks = audioQueueCapacityBlocks,
            sampleRate = sampleRate,
            blockSamples = blockSamples,
            halGapToleranceNs = halGapToleranceNs,
            onOverrun = onOverrun,
        )
        val segmentQueue = BoundedSegmentQueue(
            capacity = segmentQueueCapacity,
            onOverrun = onOverrun,
        )
        val segmenter = createSegmenter(sampleRate, epoch)
        val sessionScope = CoroutineScope(SupervisorJob())
        val triggered = AtomicBoolean(false)
        val captureFailure = AtomicReference<Throwable?>(null)
        val processedBlocks = AtomicLong(0L)
        val maxVadLagMs = AtomicLong(0L)
        val maxVadUs = AtomicLong(0L)
        val segmentsEvaluated = AtomicLong(0L)
        val maxInferUs = AtomicLong(0L)
        val staleDiscards = AtomicLong(0L)

        fun tryEmitTrigger(segmentEpoch: Long, audioTimeMs: Long, trace: ActivationLatencyTrace): Boolean {
            if (segmentEpoch != epoch || activeEpoch.get() != epoch) {
                staleDiscards.incrementAndGet()
                return false
            }
            if (!triggered.compareAndSet(false, true)) {
                staleDiscards.incrementAndGet()
                return false
            }
            // Advance epoch, unblock AudioRecord, and drain/zero queues immediately.
            trace.markTriggerAccepted()
            lastTriggerTrace = trace
            activeEpoch.compareAndSet(epoch, epoch + 1)
            runCatching { source.requestStop() }
            audioQueue.closeAndZero()
            segmentQueue.closeAndZero()
            if (onTriggerWithTrace != null) {
                onTriggerWithTrace(epoch, audioTimeMs, trace)
            } else {
                onTrigger(epoch, audioTimeMs)
            }
            return true
        }

        try {
            // Stage 3: Dedicated single-threaded FIFO neural inference worker.
            val inferJob = sessionScope.launch(inferDispatcher) {
                while (true) {
                    val seg = runInterruptible { segmentQueue.takeBlocking() } ?: break
                    try {
                        // Gate BEFORE entering native JNI.
                        if (seg.sessionEpoch != epoch || activeEpoch.get() != epoch || triggered.get()) {
                            staleDiscards.incrementAndGet()
                            continue
                        }
                        val t0 = monotonicClockNs()
                        val trace = ActivationLatencyTrace(monotonicClockNs).apply {
                            captureBlockNs = seg.captureMonotonicNs
                            audioQueueWaitUs = seg.audioQueueWaitUs
                            vadDoneNs = seg.vadDoneMonotonicNs
                            segmentQueueWaitUs = if (seg.enqueuedMonotonicNs > 0L) {
                                ((t0 - seg.enqueuedMonotonicNs) / 1_000L).coerceAtLeast(0L)
                            } else 0L
                            triggerPath = seg.kind.name
                        }
                        val matched = evaluator.evaluateSegment(seg, trace)
                        val dtUs = ((monotonicClockNs() - t0) / 1_000L).coerceAtLeast(0L)
                        updateMax(maxInferUs, dtUs)
                        segmentsEvaluated.incrementAndGet()

                        // Gate AFTER returning from native JNI (coroutine cancel cannot interrupt JNI mid-run!).
                        if (matched) {
                            if (tryEmitTrigger(seg.sessionEpoch, seg.audioTimeMs, trace)) break
                        }
                    } finally {
                        seg.zero()
                    }
                }
            }

            // Stage 2: Fast VAD consumer feeding FIFO segment queue.
            val vadJob = sessionScope.launch(vadDispatcher) {
                try {
                    while (true) {
                        ensureActive()
                        val block = runInterruptible { audioQueue.takeBlocking() } ?: break
                        try {
                            if (block.sessionEpoch != epoch || activeEpoch.get() != epoch || triggered.get()) {
                                continue
                            }
                            val beforeNs = monotonicClockNs()
                            val queueWaitUs = ((beforeNs - block.captureMonotonicNs) / 1_000L).coerceAtLeast(0L)
                            updateMax(maxVadLagMs, queueWaitUs / 1_000L)

                            if (block.discontinuityBefore) {
                                segmenter.onDiscontinuity(block.sampleOffset)
                            }
                            val segments = segmenter.process(block)
                            val afterVadNs = monotonicClockNs()
                            val vadUs = ((afterVadNs - beforeNs) / 1_000L).coerceAtLeast(0L)
                            updateMax(maxVadUs, vadUs)
                            processedBlocks.incrementAndGet()

                            for (seg in segments) {
                                if (activeEpoch.get() != epoch || triggered.get()) {
                                    seg.zero()
                                } else {
                                    seg.enqueuedMonotonicNs = afterVadNs
                                    segmentQueue.offer(seg)
                                }
                            }
                        } finally {
                            block.zero()
                        }
                    }
                } finally {
                    if (triggered.get() || activeEpoch.get() != epoch || captureFailure.get() != null) {
                        segmentQueue.closeAndZero()
                    } else {
                        segmentQueue.finishInput()
                    }
                }
            }

            // Stage 1: Real-time capture loop (never blocked by VAD or ONNX).
            val captureJob = sessionScope.launch(captureDispatcher) {
                val readBuf = ShortArray(blockSamples)
                val halDrops = LongArray(1)
                var sampleOffset = 0L
                var readyAnnounced = false
                try {
                    while (!triggered.get() && activeEpoch.get() == epoch) {
                        ensureActive()
                        halDrops[0] = 0L
                        val readCount = runInterruptible { source.read(readBuf, halDrops) }
                        if (readCount <= 0) break
                        if (!readyAnnounced) {
                            readyAnnounced = true
                            onReady()
                        }
                        val nowNs = monotonicClockNs()
                        val offered = audioQueue.offer(
                            sessionEpoch = epoch,
                            sourceBuffer = readBuf,
                            length = readCount,
                            sampleOffset = sampleOffset,
                            captureMonotonicNs = nowNs,
                            halReportedDroppedSamples = halDrops[0],
                        )
                        sampleOffset += readCount
                        if (!offered) break
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Throwable) {
                    if (!triggered.get() && activeEpoch.get() == epoch) {
                        captureFailure.compareAndSet(null, error)
                    }
                } finally {
                    readBuf.fill(0)
                    if (triggered.get() || activeEpoch.get() != epoch || captureFailure.get() != null) {
                        audioQueue.closeAndZero()
                    } else {
                        audioQueue.finishInput()
                    }
                }
            }

            captureJob.join()
            vadJob.join()
            // Wait for inferJob to drain remaining FIFO segments (on normal EOF) or exit cleanly (on trigger/error).
            inferJob.join()
        } catch (cancelled: CancellationException) {
            // Immediately invalidate epoch so any in-flight native ONNX call discards its result upon return.
            activeEpoch.incrementAndGet()
            runCatching { source.requestStop() }
            audioQueue.closeAndZero()
            segmentQueue.closeAndZero()
            throw cancelled
        } finally {
            if (activeEpoch.get() == epoch) activeEpoch.incrementAndGet()
            if (activeSource === source) activeSource = null
            audioQueue.closeAndZero()
            segmentQueue.closeAndZero()
            sessionScope.cancel()
            runCatching { segmenter.closeAndZero() }
            runCatching { source.close() }
        }

        captureFailure.get()?.let { throw it }

        val telemetry = CaptureTelemetry(
            sessionEpoch = epoch,
            capturedBlocks = audioQueue.capturedBlocks,
            processedBlocks = processedBlocks.get(),
            queueOverruns = audioQueue.queueOverruns,
            halGaps = audioQueue.halGaps,
            segmentOverruns = segmentQueue.overrunCount,
            droppedSamples = audioQueue.droppedSamples + segmentQueue.droppedSamples,
            maxQueueDepth = audioQueue.maxQueueDepth,
            maxBacklogMs = audioQueue.maxBacklogMs,
            maxCaptureToVadLagMs = maxVadLagMs.get(),
            maxVadUs = maxVadUs.get(),
            segmentsQueued = segmentQueue.queuedCount,
            segmentsEvaluated = segmentsEvaluated.get(),
            maxSegmentInferUs = maxInferUs.get(),
            staleTriggersDiscarded = staleDiscards.get(),
        )
        lastTelemetry = telemetry
        telemetry
    }

    private fun updateMax(target: AtomicLong, candidate: Long) {
        while (true) {
            val cur = target.get()
            if (candidate <= cur || target.compareAndSet(cur, candidate)) return
        }
    }
}
