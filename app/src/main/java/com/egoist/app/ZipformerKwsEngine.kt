package com.egoist.app

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.io.File
import java.nio.FloatBuffer
import java.nio.LongBuffer
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

internal data class SegmentEvaluation(
    val transcript: String,
    val kwsScore: KwsScore,
    val decision: PolicyDecision,
    val encoderFrames: Int,
    val fbankUs: Long = 0L,
    val encoderUs: Long = 0L,
    val kwsUs: Long = 0L,
    val transducerUs: Long = 0L,
    val policyUs: Long = 0L,
)

/**
 * Shared-Encoder Dual-Head Russian keyword recognition engine backed by a single ONNX Runtime instance:
 *   1. Quiet-Tolerant Silero VAD (0.61 MiB)
 *   2. Single frozen INT8 Russian Zipformer2 encoder forward pass (23.93 MiB) -> H [T, 512]
 *   3. Head 1: Zipformer2 Transducer Decoder + Joiner (1.50 MiB, 1 intra-op thread) -> greedy transcript
 *   4. Head 2: Dedicated Multi-Scale Dilated Conv1D KWS Head (0.35 MiB) -> acoustic probability
 *   5. RecognitionPolicy (default v50+rdev with selective «не» veto; v65 preserved internally)
 *
 * Thread-safety:
 * All native OrtSession executions and [close] are serialized via [vadLock] / [inferenceLock]
 * so native ONNX memory can never be freed while a JNI `run()` call is still active.
 */
internal class ZipformerKwsEngine(
    modelDir: File,
    numThreads: Int = recommendedEncoderThreads(),
    enableLowLatencyProbes: Boolean = false,
) : AutoCloseable {
    private val env: OrtEnvironment = OrtEnvironment.getEnvironment()
    private val vadSession: OrtSession
    private val encoderSession: OrtSession
    private val decoderSession: OrtSession
    private val joinerSession: OrtSession
    private val tokens: Array<String>
    val kwsHead: MultiScaleKwsHead

    private val vadLock = ReentrantLock()
    private val inferenceLock = ReentrantLock()
    private val fbankScratch = KaldiFbank.Scratch()
    @Volatile
    private var closed = false

    val vad: QuietTolerantVad

    init {
        val singleThreadOpts = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(1)
            setInterOpNumThreads(1)
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        }
        val encOpts = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(numThreads.coerceAtLeast(1))
            setInterOpNumThreads(1)
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        }
        try {
            vadSession = env.createSession(File(modelDir, FILE_VAD).absolutePath, singleThreadOpts)
            encoderSession = env.createSession(File(modelDir, FILE_ENCODER).absolutePath, encOpts)
            // Tiny per-step Transducer decoder & joiner run faster on 1 thread (no barrier sync per frame).
            decoderSession = env.createSession(File(modelDir, FILE_DECODER).absolutePath, singleThreadOpts)
            joinerSession = env.createSession(File(modelDir, FILE_JOINER).absolutePath, singleThreadOpts)
            tokens = loadTokens(File(modelDir, FILE_TOKENS))
            kwsHead = MultiScaleKwsHead.load(File(modelDir, FILE_KWS_HEAD))
            vad = QuietTolerantVad(
                env = env,
                session = vadSession,
                enableLowLatencyProbes = enableLowLatencyProbes,
            )
        } catch (error: Throwable) {
            singleThreadOpts.close()
            encOpts.close()
            close()
            throw error
        } finally {
            singleThreadOpts.close()
            encOpts.close()
        }
    }

    fun resetVad() = vadLock.withLock {
        if (!closed) vad.reset()
    }

    fun acceptVad(samples: FloatArray, length: Int = samples.size, probsOut: MutableList<Float>? = null): List<VadSegment> =
        vadLock.withLock {
            if (closed) return@withLock emptyList()
            vad.accept(samples, length, probsOut)
        }

    fun flushVadPending(): List<VadSegment> = vadLock.withLock {
        if (closed) return@withLock emptyList()
        vad.flushPending()
    }

    fun sliceVadHistory(fromSample: Long, toSample: Long): FloatArray? = vadLock.withLock {
        if (closed) return@withLock null
        vad.sliceHistory(fromSample, toSample)
    }

    /**
     * Runs ONE shared Zipformer2 encoder pass followed by BOTH the Transducer head and the
     * Dedicated Multi-Scale Conv1D KWS head. Returns null if the engine was closed.
     */
    fun evaluateSegment(
        pcm: FloatArray,
        profile: RecognitionProfile = RecognitionProfile.V50_RDEV,
        kind: SegmentKind = SegmentKind.FINAL,
        encOutCollector: ((FloatArray, Int) -> Unit)? = null,
    ): SegmentEvaluation? = inferenceLock.withLock {
        if (closed || pcm.size < QuietTolerantVad.MIN_DECODE_SAMPLES) return@withLock null
        val t0 = System.nanoTime()
        val fb = KaldiFbank.compute(pcm, fbankScratch)
        val t1 = System.nanoTime()
        if (fb.numFrames <= 0) return@withLock null

        val encOutFlat: FloatArray
        val encFrames: Int
        val xTensor = OnnxTensor.createTensor(
            env, FloatBuffer.wrap(fb.data), longArrayOf(1, fb.numFrames.toLong(), KaldiFbank.NUM_MEL_BINS.toLong()),
        )
        val lenTensor = OnnxTensor.createTensor(env, LongBuffer.wrap(longArrayOf(fb.numFrames.toLong())), longArrayOf(1))
        try {
            encoderSession.run(mapOf("x" to xTensor, "x_lens" to lenTensor)).use { result ->
                @Suppress("UNCHECKED_CAST")
                val out3d = result[0].value as Array<Array<FloatArray>>
                val outLens = result[1].value as LongArray
                encFrames = outLens[0].toInt()
                val frameMatrix = out3d[0]
                encOutFlat = FloatArray(encFrames * ENCODER_DIM)
                for (t in 0 until encFrames) {
                    frameMatrix[t].copyInto(encOutFlat, t * ENCODER_DIM)
                }
            }
        } finally {
            xTensor.close()
            lenTensor.close()
            fb.data.fill(0f)
        }
        val t2 = System.nanoTime()

        try {
            encOutCollector?.invoke(encOutFlat, encFrames)
            val kwsScore = kwsHead.score(encOutFlat, encFrames)
            val t3 = System.nanoTime()
            val transcript = greedyTransducerDecode(encOutFlat, encFrames)
            val t4 = System.nanoTime()
            val decision = when (kind) {
                SegmentKind.MID_UTTERANCE -> RecognitionPolicy.decideMidUtterance(transcript, kwsScore.maxProb)
                // Early endpoint uses verified Transducer match with acoustic corroboration;
                // low-KWS contextual hits and KWS rescue defer safely to full 320 ms FINAL context.
                SegmentKind.EARLY_ENDPOINT -> {
                    val d = RecognitionPolicy.decide(
                        transcript = transcript,
                        kwsMaxProb = kwsScore.maxProb,
                        profile = profile,
                        devRescueOverride = Float.POSITIVE_INFINITY,
                    )
                    if (d.triggered && kwsScore.maxProb < EARLY_CONTEXT_MIN_KWS) {
                        PolicyDecision(false, PolicyDecision.Reason.NONE)
                    } else {
                        d
                    }
                }
                SegmentKind.FINAL -> RecognitionPolicy.decide(
                    transcript = transcript,
                    kwsMaxProb = kwsScore.maxProb,
                    profile = profile,
                    devRescueOverride = kwsHead.devThreshold,
                )
            }
            val t5 = System.nanoTime()
            return@withLock SegmentEvaluation(
                transcript = transcript,
                kwsScore = kwsScore,
                decision = decision,
                encoderFrames = encFrames,
                fbankUs = (t1 - t0) / 1_000L,
                encoderUs = (t2 - t1) / 1_000L,
                kwsUs = (t3 - t2) / 1_000L,
                transducerUs = (t4 - t3) / 1_000L,
                policyUs = (t5 - t4) / 1_000L,
            )
        } finally {
            encOutFlat.fill(0f)
        }
    }

    /**
     * Controlled interrupted-vowel recovery («не-е-е-ет») for segments containing 1..5 brief
     * internal silence dips (50–480 ms). Only invoked when the primary evaluation did NOT trigger.
     */
    fun evaluateInterruptedRecovery(
        pcm: FloatArray,
        rawTranscript: String,
    ): SegmentEvaluation? {
        if (closed || pcm.size > MAX_INTERRUPTED_SAMPLES) return null
        val rawWords = RecognitionPolicy.tokenize(rawTranscript)
        if (rawWords.size > 4 || RecognitionPolicy.hasHardConfusable(rawWords)) return null
        val compacted = compactInternalGaps(pcm) ?: return null
        return try {
            val ev = evaluateSegment(compacted, RecognitionProfile.V50_RDEV, SegmentKind.FINAL) ?: return null
            val strictDecision = RecognitionPolicy.decideInterruptedCompacted(
                rawTranscript = rawTranscript,
                compactedTranscript = ev.transcript,
                compactedKwsMaxProb = ev.kwsScore.maxProb,
            )
            ev.copy(decision = strictDecision)
        } finally {
            compacted.fill(0f)
        }
    }

    private fun greedyTransducerDecode(encOutFlat: FloatArray, numFrames: Int): String {
        if (numFrames <= 0) return ""
        val ctx = longArrayOf(0L, 0L)
        var decOut = runDecoder(ctx)
        var dTensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(decOut), JOINER_SHAPE)
        val encFrame = FloatArray(ENCODER_DIM)
        val sb = StringBuilder(64)

        try {
            for (t in 0 until numFrames) {
                encOutFlat.copyInto(encFrame, 0, t * ENCODER_DIM, (t + 1) * ENCODER_DIM)
                val bestId = runJoinerArgmax(encFrame, dTensor)
                if (bestId != 0 && bestId in tokens.indices) {
                    sb.append(tokens[bestId])
                    ctx[0] = ctx[1]
                    ctx[1] = bestId.toLong()
                    decOut.fill(0f)
                    dTensor.close()
                    decOut = runDecoder(ctx)
                    dTensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(decOut), JOINER_SHAPE)
                }
            }
        } finally {
            dTensor.close()
            encFrame.fill(0f)
            decOut.fill(0f)
        }
        return sb.toString().replace('\u2581', ' ').trim()
    }

    private fun runDecoder(ctx: LongArray): FloatArray {
        val yTensor = OnnxTensor.createTensor(env, LongBuffer.wrap(ctx), DECODER_SHAPE)
        try {
            decoderSession.run(mapOf("y" to yTensor)).use { result ->
                @Suppress("UNCHECKED_CAST")
                return (result[0].value as Array<FloatArray>)[0].copyOf()
            }
        } finally {
            yTensor.close()
        }
    }

    private fun runJoinerArgmax(encFrame: FloatArray, dTensor: OnnxTensor): Int {
        val eTensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(encFrame), JOINER_SHAPE)
        try {
            joinerSession.run(mapOf("encoder_out" to eTensor, "decoder_out" to dTensor)).use { result ->
                @Suppress("UNCHECKED_CAST")
                val logits = (result[0].value as Array<FloatArray>)[0]
                var bestIdx = 0
                var bestVal = logits[0]
                for (i in 1 until logits.size) {
                    if (logits[i] > bestVal) {
                        bestVal = logits[i]
                        bestIdx = i
                    }
                }
                return bestIdx
            }
        } finally {
            eTensor.close()
        }
    }

    override fun close() {
        closed = true
        vadLock.withLock {
            runCatching { vad.reset() }
            runCatching { vadSession.close() }
        }
        inferenceLock.withLock {
            runCatching { encoderSession.close() }
            runCatching { decoderSession.close() }
            runCatching { joinerSession.close() }
        }
    }

    companion object {
        const val BUNDLE_NAME = "egoist-kws-ru-v1"
        const val FILE_VAD = "silero_vad.onnx"
        const val FILE_ENCODER = "encoder.int8.onnx"
        const val FILE_DECODER = "decoder.int8.onnx"
        const val FILE_JOINER = "joiner.int8.onnx"
        const val FILE_TOKENS = "tokens.txt"
        const val FILE_KWS_HEAD = "kws_head.bin"
        val REQUIRED_FILES = listOf(FILE_VAD, FILE_ENCODER, FILE_DECODER, FILE_JOINER, FILE_TOKENS, FILE_KWS_HEAD)

        private const val ENCODER_DIM = 512
        private const val EARLY_CONTEXT_MIN_KWS = 0.35f
        private const val MAX_INTERRUPTED_SAMPLES = QuietTolerantVad.SAMPLE_RATE * 42 / 10 // 4.2 s
        private val DECODER_SHAPE = longArrayOf(1, 2)
        private val JOINER_SHAPE = longArrayOf(1, ENCODER_DIM.toLong())

        fun recommendedEncoderThreads(): Int = 2

        fun hasCompleteModel(dir: File): Boolean = REQUIRED_FILES.all { File(dir, it).isFile }

        /**
         * Compacts 1..5 brief internal silence dips (50–480 ms) inside a speech segment using
         * smooth 10 ms cosine crossfades, rejoining interrupted vowels («не-е-е-ет») while
         * leaving continuous speech untouched (returns null if no qualifying internal gaps exist).
         */
        fun compactInternalGaps(pcm: FloatArray): FloatArray? {
            val frame = 160 // 10 ms @ 16 kHz
            val nFrames = pcm.size / frame
            if (nFrames < 25) return null
            val rms = FloatArray(nFrames)
            var peakRms = 0f
            for (f in 0 until nFrames) {
                var sumSq = 0.0
                val base = f * frame
                for (i in 0 until frame) {
                    val v = pcm[base + i].toDouble()
                    sumSq += v * v
                }
                val r = sqrt(sumSq / frame).toFloat()
                rms[f] = r
                if (r > peakRms) peakRms = r
            }
            if (peakRms < 0.008f) return null
            val activeThr = max(0.006f, peakRms * 0.10f)
            val gapThr = max(0.004f, peakRms * 0.06f)

            var firstSpeech = -1
            var lastSpeech = -1
            for (f in 0 until nFrames) {
                if (rms[f] >= activeThr) {
                    if (firstSpeech < 0) firstSpeech = f
                    lastSpeech = f
                }
            }
            if (firstSpeech < 0 || lastSpeech - firstSpeech < 15) return null

            val gaps = mutableListOf<IntRange>()
            var gStart = -1
            for (f in firstSpeech..lastSpeech) {
                if (rms[f] < gapThr) {
                    if (gStart < 0) gStart = f
                } else if (gStart >= 0) {
                    val gLen = f - gStart
                    if (gLen in 5..48) gaps.add(gStart until f)
                    gStart = -1
                }
            }
            if (gaps.isEmpty() || gaps.size > 5) return null

            val xfade = 160 // 10 ms smooth crossfade
            val out = FloatArray(pcm.size)
            var outLen = 0
            var cur = 0
            for (g in gaps) {
                val cutStart = (g.first * frame).coerceIn(cur, pcm.size)
                val cutEnd = (g.last * frame + frame).coerceIn(cutStart, pcm.size)
                val copyLen = cutStart - cur
                if (copyLen > 0) {
                    pcm.copyInto(out, outLen, cur, cutStart)
                    outLen += copyLen
                }
                val fade = min(xfade, min(outLen, pcm.size - cutEnd))
                if (fade > 16) {
                    val baseOut = outLen - fade
                    for (k in 0 until fade) {
                        val a = 0.5f * (1f - cos(PI * k / fade).toFloat())
                        out[baseOut + k] = out[baseOut + k] * (1f - a) + pcm[cutEnd + k] * a
                    }
                    cur = cutEnd + fade
                } else {
                    cur = cutEnd
                }
            }
            val tailLen = pcm.size - cur
            if (tailLen > 0) {
                pcm.copyInto(out, outLen, cur, pcm.size)
                outLen += tailLen
            }
            return if (outLen == out.size) out else out.copyOf(outLen)
        }

        private fun loadTokens(file: File): Array<String> {
            val entries = mutableListOf<Pair<Int, String>>()
            var maxId = 0
            file.forEachLine(Charsets.UTF_8) { line ->
                val trimmed = line.trimEnd('\r', '\n')
                val split = trimmed.lastIndexOf(' ')
                if (split > 0) {
                    val tok = trimmed.substring(0, split)
                    val id = trimmed.substring(split + 1).toInt()
                    entries.add(id to tok)
                    if (id > maxId) maxId = id
                }
            }
            val arr = Array(maxId + 1) { "" }
            for ((id, tok) in entries) arr[id] = tok
            return arr
        }
    }
}
