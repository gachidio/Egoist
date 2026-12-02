package com.egoist.app

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Focused lifecycle and background-operation regression tests for Egoist 1.2.2:
 *  - Verifies 32 ms capture blocks tolerate realistic background/screen-off AudioFlinger batching
 *    (160–400 ms wakeup pauses inside the 1-second kernel buffer) without falsely resetting VAD.
 *  - Verifies genuine HAL overruns (>750 ms or kernel buffer wrap) still report discontinuity.
 *  - Verifies repeated background activations, restart after playback, manual background stop,
 *    and explicit deactivation without an active main activity.
 */
class BackgroundOperationTest {
    @Test
    fun backgroundBatchingJitterDoesNotFalselyResetVadWith32msBlocks() = runBlocking {
        // Simulate screen-off / background cgroup audio batching:
        // AudioFlinger sleeps 220 ms then delivers 7 buffered 32 ms (512-sample) blocks rapidly.
        // Zero samples are lost inside the 1000 ms AudioRecord buffer, so VAD MUST NOT reset!
        val fakeClockNs = AtomicLong(1_000_000_000L)
        val overruns = CopyOnWriteArrayList<OverrunEvent>()
        val discontinuities = AtomicInteger(0)
        val triggers = CopyOnWriteArrayList<Long>()

        val source = object : AudioFrameSource {
            override val sampleRate = 16_000
            override val blockSamples = 512 // 32 ms
            private var idx = 0
            override fun read(buffer: ShortArray, halDroppedFramesOut: LongArray?): Int {
                if (idx >= 21) return 0
                // Every 7 blocks, advance monotonic clock by 220 ms (simulating background batching),
                // then deliver the next 6 buffered blocks 1 ms apart.
                val stepNs = if (idx > 0 && idx % 7 == 0) 220_000_000L else 1_000_000L
                fakeClockNs.addAndGet(stepNs)
                buffer.fill((idx + 1).toShort())
                idx++
                return blockSamples
            }
            override fun close() {}
        }

        val monitor = NonBlockingAudioMonitor(
            audioQueueCapacityBlocks = 160,
            segmentQueueCapacity = 6,
            halGapToleranceNs = 750_000_000L,
            monotonicClockNs = fakeClockNs::get,
            onOverrun = overruns::add,
        )

        val tel = monitor.listenSession(
            openSource = { source },
            createSegmenter = { _, epoch ->
                object : VadSegmenter {
                    var blocksSeen = 0
                    override fun onDiscontinuity(atSampleOffset: Long) {
                        discontinuities.incrementAndGet()
                        blocksSeen = 0 // Mirrors engine.resetVad() wiping in-progress speech!
                    }
                    override fun process(block: AudioBlock): List<PendingSegment> {
                        blocksSeen++
                        return if (blocksSeen == 18) {
                            listOf(PendingSegment(epoch, 1L, 576L, FloatArray(320) { 1f }, kind = SegmentKind.EARLY_ENDPOINT))
                        } else emptyList()
                    }
                    override fun closeAndZero() {}
                }
            },
            evaluator = object : SegmentEvaluator { override fun evaluate(pcm: FloatArray) = true },
            onReady = {},
            onTrigger = { _, ms -> triggers.add(ms) },
        )

        assertEquals("Background 220 ms batching must NOT trigger false HAL discontinuity", 0, discontinuities.get())
        assertEquals(0L, tel.halGaps)
        assertEquals(0, overruns.size)
        assertEquals(listOf(576L), triggers.toList())
    }

    @Test
    fun genuineStallBeyondKernelBufferStillFlagsDiscontinuity() = runBlocking {
        val fakeClockNs = AtomicLong(1_000_000_000L)
        val overruns = CopyOnWriteArrayList<OverrunEvent>()
        val discontinuities = AtomicInteger(0)

        val source = object : AudioFrameSource {
            override val sampleRate = 16_000
            override val blockSamples = 512
            private var idx = 0
            override fun read(buffer: ShortArray, halDroppedFramesOut: LongArray?): Int {
                if (idx >= 6) return 0
                // Block #3 suffers a genuine 950 ms stall (> 750 ms tolerance)
                fakeClockNs.addAndGet(if (idx == 3) 950_000_000L else 32_000_000L)
                buffer.fill(1)
                idx++
                return blockSamples
            }
            override fun close() {}
        }

        val monitor = NonBlockingAudioMonitor(
            audioQueueCapacityBlocks = 160,
            halGapToleranceNs = 750_000_000L,
            monotonicClockNs = fakeClockNs::get,
            onOverrun = overruns::add,
        )
        val tel = monitor.listenSession(
            openSource = { source },
            createSegmenter = { _, _ ->
                object : VadSegmenter {
                    override fun onDiscontinuity(atSampleOffset: Long) { discontinuities.incrementAndGet() }
                    override fun process(block: AudioBlock) = emptyList<PendingSegment>()
                    override fun closeAndZero() {}
                }
            },
            evaluator = object : SegmentEvaluator { override fun evaluate(pcm: FloatArray) = false },
            onReady = {},
            onTrigger = { _, _ -> },
        )

        assertEquals(1, discontinuities.get())
        assertEquals(1L, tel.halGaps)
        assertTrue(overruns.any { it.kind == OverrunEvent.Kind.HAL_TIMESTAMP_GAP })
    }

    @Test
    fun repeatedBackgroundActivationsAndRestartAfterPlaybackWorkWithoutVisibleActivity() = runBlocking {
        val machine = SessionMachine()
        val monitor = NonBlockingAudioMonitor(audioQueueCapacityBlocks = 64, segmentQueueCapacity = 4)
        val sourceCloses = AtomicInteger(0)
        val sourceStops = AtomicInteger(0)

        // Arm while activity visible, then minimize/destroy activity (AppState.mainVisible = false).
        assertTrue(machine.arm())
        AppState.mainVisible = false

        // Cycle 1 & Cycle 2: two consecutive background activations + soundtrack completions + automatic mic restarts.
        for (cycle in 1..2) {
            val triggerCount = AtomicInteger(0)
            val source = object : AudioFrameSource {
                override val sampleRate = 16_000
                override val blockSamples = 512
                private var n = 0
                private var stopped = false
                override fun read(buffer: ShortArray, halDroppedFramesOut: LongArray?): Int {
                    if (stopped || n >= 15) return 0
                    Thread.sleep(5L)
                    buffer.fill(1)
                    n++
                    return blockSamples
                }
                override fun requestStop() {
                    stopped = true
                    sourceStops.incrementAndGet()
                }
                override fun close() { sourceCloses.incrementAndGet() }
            }

            monitor.listenSession(
                openSource = { source },
                createSegmenter = { _, epoch ->
                    object : VadSegmenter {
                        override fun onDiscontinuity(atSampleOffset: Long) {}
                        override fun process(block: AudioBlock): List<PendingSegment> =
                            if (block.sequence == 2L) listOf(PendingSegment(epoch, 1L, 96L, FloatArray(160) { 1f }))
                            else emptyList()
                        override fun closeAndZero() {}
                    }
                },
                evaluator = object : SegmentEvaluator { override fun evaluate(pcm: FloatArray) = true },
                onReady = { machine.listening() },
                onTrigger = { _, _ ->
                    triggerCount.incrementAndGet()
                    val sessionId = requireNotNull(machine.begin(automatic = true))
                    assertEquals(Mode.PLAYING, machine.state.value.mode)
                    assertTrue(machine.audioStarted(sessionId))
                    // Mid-soundtrack video sync position when screen turns on later
                    assertEquals(1_250L, videoPosition(audioMs = 11_250L, videoDurationMs = 5_000L))
                    // Soundtrack finishes -> service returns to STARTING(restartingAfterPlayback=true) while still armed
                    assertTrue(machine.finish(sessionId, error = null))
                    assertEquals(Mode.STARTING, machine.state.value.mode)
                    assertTrue(machine.state.value.armed)
                    assertTrue(machine.state.value.restartingAfterPlayback)
                },
            )
            assertEquals("Cycle $cycle must trigger in background", 1, triggerCount.get())
        }

        assertEquals(2, sourceCloses.get())
        assertTrue(sourceStops.get() >= 2)

        // Manual stop while playing in background + explicit disarm cleanup
        machine.listening()
        val s3 = requireNotNull(machine.begin(automatic = true))
        assertTrue(machine.finish(s3))
        machine.disarm()
        assertFalse(machine.state.value.armed)
        assertEquals(Mode.DISARMED, machine.state.value.mode)
        assertNull(machine.sessionId)
    }

    @Test
    fun explicitBackgroundDisarmUnblocksCaptureAndLeavesCleanState() = runBlocking {
        val monitor = NonBlockingAudioMonitor(audioQueueCapacityBlocks = 32, segmentQueueCapacity = 4)
        val stopped = AtomicInteger(0)
        val closed = AtomicInteger(0)

        val job = launch(Dispatchers.Default) {
            try {
                monitor.listenSession(
                    openSource = {
                        object : AudioFrameSource {
                            override val sampleRate = 16_000
                            override val blockSamples = 512
                            override fun read(buffer: ShortArray, halDroppedFramesOut: LongArray?): Int {
                                if (stopped.get() > 0) return 0
                                Thread.sleep(15L)
                                buffer.fill(1)
                                return blockSamples
                            }
                            override fun requestStop() { stopped.incrementAndGet() }
                            override fun close() { closed.incrementAndGet() }
                        }
                    },
                    createSegmenter = { _, _ ->
                        object : VadSegmenter {
                            override fun onDiscontinuity(atSampleOffset: Long) {}
                            override fun process(block: AudioBlock) = emptyList<PendingSegment>()
                            override fun closeAndZero() {}
                        }
                    },
                    evaluator = object : SegmentEvaluator { override fun evaluate(pcm: FloatArray) = false },
                    onReady = {},
                    onTrigger = { _, _ -> throw AssertionError("Must not trigger after disarm") },
                )
            } catch (_: CancellationException) {
                // Expected on disarm
            }
        }

        delay(60L)
        monitor.invalidateActiveSession()
        job.cancel()
        job.join()

        assertTrue(stopped.get() >= 1)
        assertEquals(1, closed.get())
    }
}
