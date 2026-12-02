package com.egoist.app

import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioCapturePipelineTest {
    private class PacedFakeSource(
        override val sampleRate: Int = 16_000,
        override val blockSamples: Int = 1_280,
        private val totalBlocks: Int,
        private val paceMsPerBlock: Long = 0L,
        private val injectHalDropAtBlock: Int = -1,
        private val halDropSamples: Long = 0L,
        private val failAtBlock: Int = -1,
    ) : AudioFrameSource {
        private var idx = 0
        var closed = false; private set
        val maxReadGapMs = AtomicLong(0L)
        private var prevReadNs = -1L

        override fun read(buffer: ShortArray, halDroppedFramesOut: LongArray?): Int {
            val now = System.nanoTime()
            if (prevReadNs >= 0L) {
                val gapMs = (now - prevReadNs) / 1_000_000L
                val cur = maxReadGapMs.get()
                if (gapMs > cur) maxReadGapMs.set(gapMs)
            }
            prevReadNs = now
            if (idx == failAtBlock) throw IOException("Simulated microphone error")
            if (idx >= totalBlocks) return 0
            if (paceMsPerBlock > 0L) Thread.sleep(paceMsPerBlock)
            val seq = idx++
            buffer.fill((seq + 1).toShort())
            if (seq == injectHalDropAtBlock && halDroppedFramesOut != null) {
                halDroppedFramesOut[0] = halDropSamples
            }
            return blockSamples
        }

        override fun close() {
            closed = true
        }
    }

    @Test
    fun captureNeverBlocksDuringSlowInferenceAndPreservesTimestamps() = runBlocking {
        val overruns = CopyOnWriteArrayList<OverrunEvent>()
        val source = PacedFakeSource(totalBlocks = 20, paceMsPerBlock = 15L)
        val monitor = NonBlockingAudioMonitor(audioQueueCapacityBlocks = 32, onOverrun = overruns::add)
        val seenOffsets = CopyOnWriteArrayList<Long>()

        val tel = monitor.listenSession(
            openSource = { source },
            createSegmenter = { _, epoch ->
                object : VadSegmenter {
                    override fun onDiscontinuity(atSampleOffset: Long) {}
                    override fun process(block: AudioBlock): List<PendingSegment> {
                        seenOffsets.add(block.sampleOffset)
                        return if (block.sequence == 3L) {
                            listOf(PendingSegment(epoch, 1L, 320L, FloatArray(3_200)))
                        } else emptyList()
                    }
                    override fun closeAndZero() {}
                }
            },
            evaluator = object : SegmentEvaluator {
                override fun evaluate(pcm: FloatArray): Boolean {
                    Thread.sleep(250L) // Heavy native ONNX call
                    return false
                }
            },
            onReady = {},
            onTrigger = { _, _ -> throw AssertionError("Unexpected trigger") },
        )

        assertEquals(20L, tel.capturedBlocks)
        assertEquals(20L, tel.processedBlocks)
        assertEquals(1L, tel.segmentsEvaluated)
        assertEquals(0L, tel.queueOverruns)
        assertEquals(0, overruns.size)
        assertTrue("Capture stalled: maxReadGapMs=${source.maxReadGapMs.get()}", source.maxReadGapMs.get() < 120L)
        assertEquals((0L until 20L).map { it * 1_280L }, seenOffsets.toList())
        assertTrue(source.closed)
    }

    @Test
    fun explicitOverrunAndHalGapDetectionFlagsDiscontinuity() = runBlocking {
        val overruns = CopyOnWriteArrayList<OverrunEvent>()
        val discontinuities = CopyOnWriteArrayList<Long>()
        val q = BoundedAudioQueue(capacityBlocks = 2, sampleRate = 16_000, blockSamples = 1_280, onOverrun = overruns::add)
        val buf = ShortArray(1_280) { 7 }
        for (i in 0 until 4) {
            q.offer(1L, buf, 1_280, i * 1_280L, i * 80_000_000L)
        }
        val first = requireNotNull(q.takeBlocking())
        val second = requireNotNull(q.takeBlocking())
        assertEquals(2L, q.queueOverruns)
        assertTrue(first.discontinuityBefore)
        assertEquals(2 * 1_280L, first.sampleOffset)
        assertEquals(3 * 1_280L, second.sampleOffset)
        first.zero(); second.zero(); q.closeAndZero()

        val source = PacedFakeSource(totalBlocks = 6, injectHalDropAtBlock = 3, halDropSamples = 2_560L)
        val monitor = NonBlockingAudioMonitor(audioQueueCapacityBlocks = 16, onOverrun = overruns::add)
        val tel = monitor.listenSession(
            openSource = { source },
            createSegmenter = { _, _ ->
                object : VadSegmenter {
                    override fun onDiscontinuity(atSampleOffset: Long) { discontinuities.add(atSampleOffset) }
                    override fun process(block: AudioBlock) = emptyList<PendingSegment>()
                    override fun closeAndZero() {}
                }
            },
            evaluator = object : SegmentEvaluator { override fun evaluate(pcm: FloatArray) = false },
            onReady = {},
            onTrigger = { _, _ -> },
        )
        assertEquals(1L, tel.halGaps)
        assertEquals(listOf(3 * 1_280L), discontinuities.toList())
        assertTrue(overruns.any { it.kind == OverrunEvent.Kind.HAL_TIMESTAMP_GAP })
        assertTrue(overruns.any { it.kind == OverrunEvent.Kind.QUEUE_OVERFLOW })
    }

    @Test
    fun fifoSegmentQueueDoesNotCancelEarlierValidKeywordDetection() = runBlocking {
        // Two speech segments arrive back-to-back within the same session:
        // Segment 1 contains «нет» (takes 120 ms to evaluate); Segment 2 arrives 20 ms later and is negative.
        // Segment 2 MUST NOT cancel Segment 1!
        val monitor = NonBlockingAudioMonitor(audioQueueCapacityBlocks = 16, segmentQueueCapacity = 4)
        val triggers = CopyOnWriteArrayList<Long>()
        val evaluated = CopyOnWriteArrayList<Float>()

        monitor.listenSession(
            openSource = { PacedFakeSource(totalBlocks = 10, paceMsPerBlock = 10L) },
            createSegmenter = { _, epoch ->
                object : VadSegmenter {
                    override fun onDiscontinuity(atSampleOffset: Long) {}
                    override fun process(block: AudioBlock): List<PendingSegment> = when (block.sequence) {
                        1L -> listOf(PendingSegment(epoch, 1L, 160L, FloatArray(100) { 1f })) // valid «нет»
                        2L -> listOf(PendingSegment(epoch, 2L, 240L, FloatArray(100) { 2f })) // later negative
                        else -> emptyList()
                    }
                    override fun closeAndZero() {}
                }
            },
            evaluator = object : SegmentEvaluator {
                override fun evaluate(pcm: FloatArray): Boolean {
                    val marker = pcm[0]
                    evaluated.add(marker)
                    Thread.sleep(120L)
                    return marker == 1f
                }
            },
            onReady = {},
            onTrigger = { _, audioMs -> triggers.add(audioMs) },
        )

        assertEquals(listOf(160L), triggers.toList())
        assertEquals(listOf(1f), evaluated.toList())
    }

    @Test
    fun boundedSegmentQueuePreventsUnboundedBacklogWithExplicitOverrun() {
        val events = CopyOnWriteArrayList<OverrunEvent>()
        val q = BoundedSegmentQueue(capacity = 2, onOverrun = events::add)
        q.offer(PendingSegment(1L, 1L, 100L, FloatArray(160) { 1f }))
        q.offer(PendingSegment(1L, 2L, 200L, FloatArray(160) { 2f }))
        q.offer(PendingSegment(1L, 3L, 300L, FloatArray(160) { 3f }))
        assertEquals(1L, q.overrunCount)
        assertEquals(1, events.size)
        assertEquals(OverrunEvent.Kind.SEGMENT_QUEUE_OVERFLOW, events[0].kind)
        assertEquals(2L, q.takeBlocking()?.sequence)
        assertEquals(3L, q.takeBlocking()?.sequence)
        q.closeAndZero()
    }

    @Test
    fun staleNonInterruptibleNativeInferenceCannotTriggerAfterStopOrInNextSession() = runBlocking {
        val monitor = NonBlockingAudioMonitor(audioQueueCapacityBlocks = 16, segmentQueueCapacity = 4)
        val triggers = CopyOnWriteArrayList<Pair<Long, Long>>()
        val enteredNativeJni = CountDownLatch(1)
        val finishNativeJni = CountDownLatch(1)
        val evalCalls = AtomicInteger(0)

        val session1 = launch(Dispatchers.Default) {
            try {
                monitor.listenSession(
                    openSource = { PacedFakeSource(totalBlocks = 50, paceMsPerBlock = 15L) },
                    createSegmenter = { _, epoch ->
                        object : VadSegmenter {
                            override fun onDiscontinuity(atSampleOffset: Long) {}
                            override fun process(block: AudioBlock): List<PendingSegment> =
                                if (block.sequence == 1L) listOf(PendingSegment(epoch, 1L, 160L, FloatArray(160) { 1f }))
                                else emptyList()
                            override fun closeAndZero() {}
                        }
                    },
                    evaluator = object : SegmentEvaluator {
                        override fun evaluate(pcm: FloatArray): Boolean {
                            evalCalls.incrementAndGet()
                            enteredNativeJni.countDown()
                            // Simulate non-interruptible C++ ONNX JNI call that ignores coroutine cancel!
                            var done = false
                            while (!done) {
                                try {
                                    done = finishNativeJni.await(2, TimeUnit.SECONDS)
                                } catch (_: InterruptedException) {
                                    // Native JNI ignores JVM thread interrupts until C++ returns
                                }
                            }
                            return true // Stale positive arriving AFTER session 1 stopped!
                        }
                    },
                    onReady = {},
                    onTrigger = { ep, ms -> triggers.add(ep to ms) },
                )
            } catch (_: CancellationException) {
                // Expected cancellation
            }
        }

        assertTrue(enteredNativeJni.await(2, TimeUnit.SECONDS))
        // Cancel session 1 while native JNI is still executing inside C++
        monitor.invalidateActiveSession()
        session1.cancel()
        delay(50L)
        // Now let the stale JNI return true AFTER session 1 was cancelled!
        finishNativeJni.countDown()
        session1.join()
        delay(80L)

        assertEquals("Stale native inference must NEVER emit a delayed trigger", 0, triggers.size)

        // Restart session 2 cleanly (simulating microphone resume after playback)
        val tel2 = monitor.listenSession(
            openSource = { PacedFakeSource(totalBlocks = 10, paceMsPerBlock = 5L) },
            createSegmenter = { _, epoch ->
                object : VadSegmenter {
                    override fun onDiscontinuity(atSampleOffset: Long) {}
                    override fun process(block: AudioBlock): List<PendingSegment> =
                        if (block.sequence == 3L) listOf(PendingSegment(epoch, 2L, 320L, FloatArray(160) { 2f }))
                        else emptyList()
                    override fun closeAndZero() {}
                }
            },
            evaluator = object : SegmentEvaluator { override fun evaluate(pcm: FloatArray) = true },
            onReady = {},
            onTrigger = { ep, ms -> triggers.add(ep to ms) },
        )

        assertEquals(1, triggers.size)
        assertTrue(triggers[0].first > 1L)
        assertEquals(320L, triggers[0].second)
        assertEquals(triggers[0].first, tel2.sessionEpoch)
    }

    @Test
    fun droppableMidUtteranceProbeNeverEvictsQueuedFifoSegment() {
        val events = CopyOnWriteArrayList<OverrunEvent>()
        val q = BoundedSegmentQueue(capacity = 2, onOverrun = events::add)
        q.offer(PendingSegment(1L, 1L, 100L, FloatArray(160) { 1f }, kind = SegmentKind.FINAL))
        // Mid-utterance probe offered while queue is non-empty is silently dropped with zero overrun!
        val accepted = q.offer(PendingSegment(1L, 2L, 150L, FloatArray(160) { 2f }, kind = SegmentKind.MID_UTTERANCE))
        assertEquals(false, accepted)
        assertEquals(0L, q.overrunCount)
        assertEquals(0, events.size)
        assertEquals(1L, q.takeBlocking()?.sequence)
        q.closeAndZero()
    }

    @Test
    fun triggerInvokesRequestStopImmediatelyToUnblockCapture() = runBlocking {
        val stopRequested = AtomicInteger(0)
        val source = object : AudioFrameSource {
            override val sampleRate = 16_000
            override val blockSamples = 512
            private var n = 0
            override fun read(buffer: ShortArray, halDroppedFramesOut: LongArray?): Int {
                if (stopRequested.get() > 0 || n >= 20) return 0
                Thread.sleep(10L)
                n++
                buffer.fill(1)
                return blockSamples
            }
            override fun requestStop() { stopRequested.incrementAndGet() }
            override fun close() {}
        }
        val monitor = NonBlockingAudioMonitor(audioQueueCapacityBlocks = 16, segmentQueueCapacity = 4)
        var capturedTrace: ActivationLatencyTrace? = null
        monitor.listenSession(
            openSource = { source },
            createSegmenter = { _, epoch ->
                object : VadSegmenter {
                    override fun onDiscontinuity(atSampleOffset: Long) {}
                    override fun process(block: AudioBlock): List<PendingSegment> =
                        if (block.sequence == 1L) listOf(
                            PendingSegment(
                                sessionEpoch = epoch,
                                sequence = 1L,
                                audioTimeMs = 64L,
                                pcm = FloatArray(160) { 1f },
                                kind = SegmentKind.EARLY_ENDPOINT,
                                captureMonotonicNs = block.captureMonotonicNs,
                                vadDoneMonotonicNs = System.nanoTime(),
                            )
                        ) else emptyList()
                    override fun closeAndZero() {}
                }
            },
            evaluator = object : SegmentEvaluator { override fun evaluate(pcm: FloatArray) = true },
            onReady = {},
            onTrigger = { _, _ -> },
            onTriggerWithTrace = { _, _, trace -> capturedTrace = trace },
        )
        assertTrue("requestStop() must be called on trigger", stopRequested.get() >= 1)
        assertTrue("Trace must capture monotonic triggerAcceptedNs", (capturedTrace?.triggerAcceptedNs ?: 0L) > 0L)
    }

    @Test(expected = IOException::class)
    fun hardwareCaptureErrorPropagatesCleanly() = runBlocking {
        val monitor = NonBlockingAudioMonitor()
        monitor.listenSession(
            openSource = { PacedFakeSource(totalBlocks = 10, failAtBlock = 2) },
            createSegmenter = { _, _ ->
                object : VadSegmenter {
                    override fun onDiscontinuity(atSampleOffset: Long) {}
                    override fun process(block: AudioBlock) = emptyList<PendingSegment>()
                    override fun closeAndZero() {}
                }
            },
            evaluator = object : SegmentEvaluator { override fun evaluate(pcm: FloatArray) = false },
            onReady = {},
            onTrigger = { _, _ -> },
        )
        Unit
    }
}
