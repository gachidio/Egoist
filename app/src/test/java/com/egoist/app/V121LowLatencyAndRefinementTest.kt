package com.egoist.app

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipInputStream
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.tukaani.xz.XZInputStream

/**
 * End-to-end v1.2.1 latency benchmark, «не» hard-negative verification, interrupted-vowel
 * «не-е-е-ет» verification, and before-vs-after regression suite exercising the ACTUAL production
 * [ZipformerKwsEngine], [QuietTolerantVad], and [ProductionSegmentEvaluator].
 */
class V121LowLatencyAndRefinementTest {
    @get:Rule
    val temp = TemporaryFolder()

    private fun projectRoot(): File {
        val cwd = File(System.getProperty("user.dir") ?: ".")
        return if (File(cwd, "app/src/main/assets").isDirectory) cwd else cwd.parentFile
    }

    private fun extractPackagedBundle(): File {
        val asset = File(projectRoot(), "app/src/main/assets/${ZipformerKwsEngine.BUNDLE_NAME}.zip.xz")
        assertTrue("Missing packaged model asset", asset.isFile)
        val outDir = temp.newFolder(ZipformerKwsEngine.BUNDLE_NAME)
        asset.inputStream().buffered().use { compressed ->
            ZipInputStream(XZInputStream(compressed, 16 * 1024).buffered()).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    val rel = entry.name.removePrefix("${ZipformerKwsEngine.BUNDLE_NAME}/")
                    if (rel.isEmpty()) continue
                    val target = File(outDir, rel).canonicalFile
                    if (entry.isDirectory) target.mkdirs()
                    else {
                        target.parentFile?.mkdirs()
                        target.outputStream().buffered().use { zip.copyTo(it) }
                    }
                }
            }
        }
        return outDir
    }

    private fun readWavFloat16k(path: File): FloatArray {
        val bytes = path.readBytes()
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        var pos = 12
        while (pos + 8 <= bytes.size) {
            val id = String(bytes, pos, 4, Charsets.US_ASCII)
            val size = buf.getInt(pos + 4)
            pos += 8
            if (id == "data") {
                val count = size / 2
                return FloatArray(count) { i -> buf.getShort(pos + i * 2) / 32768f }
            }
            pos += size + (size and 1)
        }
        throw IllegalArgumentException("Missing data chunk in $path")
    }

    private fun percentile(sorted: List<Double>, p: Double): Double {
        if (sorted.isEmpty()) return 0.0
        val idx = ((sorted.size - 1) * p).roundToInt().coerceIn(0, sorted.lastIndex)
        return sorted[idx]
    }

    private data class RunOutcome(
        val triggered: Boolean,
        val emitMs: Long,
        val path: String,
        val fbankUs: Long,
        val encoderUs: Long,
        val kwsUs: Long,
        val transducerUs: Long,
        val policyUs: Long,
        val totalEvalMs: Double,
    )

    private fun runStream(
        engine: ZipformerKwsEngine,
        evaluator: ProductionSegmentEvaluator,
        pcm: FloatArray,
        blockSamples: Int,
        profile: RecognitionProfile = RecognitionProfile.V50_RDEV,
        useProductionEvaluator: Boolean = true,
    ): RunOutcome {
        engine.resetVad()
        evaluator.resetState()
        val tailPad = 16_000 * 800 / 1000
        val totalLen = pcm.size + tailPad
        val padRem = (QuietTolerantVad.WINDOW - (totalLen % QuietTolerantVad.WINDOW)) % QuietTolerantVad.WINDOW
        val padded = pcm.copyOf(totalLen + padRem)

        var off = 0
        var seq = 0L
        while (off < padded.size) {
            val end = min(off + blockSamples, padded.size)
            val chunk = padded.copyOfRange(off, end)
            val segs = engine.acceptVad(chunk, chunk.size)
            for (seg in segs) {
                val trace = ActivationLatencyTrace(System::nanoTime)
                val t0 = System.nanoTime()
                val hit = if (useProductionEvaluator) {
                    val pending = PendingSegment(
                        sessionEpoch = 1L,
                        sequence = ++seq,
                        audioTimeMs = seg.emitMs,
                        pcm = seg.pcm,
                        kind = seg.kind,
                        utteranceId = seg.utteranceId,
                        speechStartSample = seg.speechStartSample,
                        speechEndSample = seg.speechEndSample,
                        speechContinuedSinceEarly = seg.speechContinuedSinceEarly,
                    )
                    evaluator.evaluateSegment(pending, trace)
                } else {
                    val ev = engine.evaluateSegment(seg.pcm, profile, SegmentKind.FINAL)
                    if (ev != null) {
                        trace.fbankUs = ev.fbankUs
                        trace.encoderUs = ev.encoderUs
                        trace.kwsUs = ev.kwsUs
                        trace.transducerUs = ev.transducerUs
                        trace.policyUs = ev.policyUs
                    }
                    ev?.decision?.triggered == true
                }
                val evalMs = (System.nanoTime() - t0) / 1e6
                if (hit) {
                    return RunOutcome(
                        triggered = true,
                        emitMs = seg.emitMs,
                        path = trace.triggerPath,
                        fbankUs = trace.fbankUs,
                        encoderUs = trace.encoderUs,
                        kwsUs = trace.kwsUs,
                        transducerUs = trace.transducerUs,
                        policyUs = trace.policyUs,
                        totalEvalMs = evalMs,
                    )
                }
            }
            off = end
        }
        for (seg in engine.flushVadPending()) {
            val trace = ActivationLatencyTrace(System::nanoTime)
            val t0 = System.nanoTime()
            val hit = if (useProductionEvaluator) {
                val pending = PendingSegment(
                    sessionEpoch = 1L,
                    sequence = ++seq,
                    audioTimeMs = seg.emitMs,
                    pcm = seg.pcm,
                    kind = seg.kind,
                    utteranceId = seg.utteranceId,
                    speechStartSample = seg.speechStartSample,
                    speechEndSample = seg.speechEndSample,
                    speechContinuedSinceEarly = seg.speechContinuedSinceEarly,
                )
                evaluator.evaluateSegment(pending, trace)
            } else {
                engine.evaluateSegment(seg.pcm, profile, SegmentKind.FINAL)?.decision?.triggered == true
            }
            val evalMs = (System.nanoTime() - t0) / 1e6
            if (hit) {
                return RunOutcome(
                    triggered = true,
                    emitMs = seg.emitMs,
                    path = trace.triggerPath,
                    fbankUs = trace.fbankUs,
                    encoderUs = trace.encoderUs,
                    kwsUs = trace.kwsUs,
                    transducerUs = trace.transducerUs,
                    policyUs = trace.policyUs,
                    totalEvalMs = evalMs,
                )
            }
        }
        return RunOutcome(false, 0L, "NONE", 0, 0, 0, 0, 0, 0.0)
    }

    @Test
    fun verifyBeforeAfterLatencyNeHardNegativesInterruptedVowelAndRegression() {
        val research = File(projectRoot(), "outputs/recognition/research")
        val phoneDir = File(projectRoot(), "outputs/recognition/v1.1.1/decoded-phone")
        assumeTrue("Dev corpora absent; skipping v1.2.1 benchmark test", research.isDirectory && phoneDir.isDirectory)

        val modelDir = extractPackagedBundle()
        val fixDir = File(research, "corpora/fixtures")
        val mswcFixDir = File(research, "corpora/mswc-fixtures")
        val hardDir = File(research, "corpora/hard")
        val v110Dir = File(research, "corpora/v110-fixtures")

        val phoneWavs = phoneDir.listFiles { f -> f.extension == "wav" }!!.sortedBy { it.name }

        // Warmup & measure BASELINE (v1.2.0 mode: probes=false, block=80ms, 2 threads) vs PRODUCTION v1.2.1 (probes=true, block=32ms, 3 threads)
        val mswcLines = File(research, "corpora/mswc-isolated-speaker-holdout-eval-timed.tsv").readLines(Charsets.UTF_8).filter { it.isNotBlank() }
        val mh = mswcLines.first().removePrefix("\uFEFF").split('\t')
        val mExp = mh.indexOf("expected"); val mWav = mh.indexOf("wav"); val mEnd = mh.indexOf("keyword_end_ms")

        val rincoLines = File(research, "corpora/rinco-prosody-eval.tsv").readLines(Charsets.UTF_8).filter { it.isNotBlank() }
        val rh = rincoLines.first().removePrefix("\uFEFF").split('\t')
        val rExp = rh.indexOf("expected"); val rWav = rh.indexOf("wav"); val rEnd = rh.indexOf("keyword_end_ms")

        val baseMswcVad = mutableListOf<Double>(); val baseMswcTot = mutableListOf<Double>()
        val baseRincoVad = mutableListOf<Double>(); val baseRincoTot = mutableListOf<Double>()
        val baseEncMs = mutableListOf<Double>(); val baseTrMs = mutableListOf<Double>()
        var baseInterrupted = 0

        val v121MswcVad = mutableListOf<Double>(); val v121MswcTot = mutableListOf<Double>()
        val v121RincoVad = mutableListOf<Double>(); val v121RincoTot = mutableListOf<Double>()
        val v121FbankMs = mutableListOf<Double>(); val v121EncMs = mutableListOf<Double>()
        val v121KwsMs = mutableListOf<Double>(); val v121TrMs = mutableListOf<Double>()
        val pathCounts = mutableMapOf<String, Int>()

        // Interrupted vowel «не-е-е-ет» suite (25 cases)
        fun insertGaps(pcm: FloatArray, numGaps: Int, gapMs: Int): FloatArray {
            val win = 160
            var s = 0; var e = pcm.size
            for (i in 0 until pcm.size - win step win) {
                var p = 0.0; for (j in 0 until win) p += pcm[i + j] * pcm[i + j]
                if (sqrt(p / win) > 0.015) { s = i; break }
            }
            for (i in pcm.size - win downTo s step win) {
                var p = 0.0; for (j in 0 until win) p += pcm[i + j] * pcm[i + j]
                if (sqrt(p / win) > 0.015) { e = i + win; break }
            }
            val al = e - s; val gs = gapMs * 16
            val cps = IntArray(numGaps) { g -> s + (al * (0.28 + 0.44 * (g + 1) / (numGaps + 1))).toInt() }
            val out = ArrayList<Float>(pcm.size + numGaps * gs)
            var prev = 0; val fade = 160
            for (cp in cps) {
                for (i in prev until cp) out.add(if (cp - i < fade) pcm[i] * (cp - i) / fade.toFloat() else pcm[i])
                repeat(gs) { out.add(0f) }
                prev = cp
            }
            for (i in prev until pcm.size) out.add(if (i - prev < fade && prev > 0) pcm[i] * (i - prev) / fade.toFloat() else pcm[i])
            return out.toFloatArray()
        }
        val interruptedPos = mutableListOf<Pair<String, FloatArray>>()
        val baseClips = listOf("rinco_prol" to File(fixDir, "rinco-q-173-004.wav")) +
            phoneWavs.filter { it.nameWithoutExtension in setOf("12-15", "12-24", "12-27", "12-45") }.map { it.nameWithoutExtension to it }
        for ((bn, f) in baseClips) {
            val p = readWavFloat16k(f)
            for ((ng, gms) in listOf(1 to 180, 1 to 360, 2 to 180, 2 to 360, 3 to 180)) {
                interruptedPos.add("${bn}_${ng}x${gms}ms" to insertGaps(p, ng, gms))
            }
        }

        // 1. Run BASELINE (v1.2.0 mode) on timed positives + interrupted vowel
        ZipformerKwsEngine(modelDir, numThreads = 2, enableLowLatencyProbes = false).use { baseEngine ->
            val dummyEval = ProductionSegmentEvaluator(baseEngine)
            // Warmup
            repeat(2) { runStream(baseEngine, dummyEval, readWavFloat16k(phoneWavs.first()), 1_280, useProductionEvaluator = false) }
            for (line in mswcLines.drop(1)) {
                val c = line.split('\t')
                if (c[mExp] != "1") continue
                val f = File(mswcFixDir, File(c[mWav]).name)
                if (!f.isFile) continue
                val r = runStream(baseEngine, dummyEval, readWavFloat16k(f), 1_280, useProductionEvaluator = false)
                if (r.triggered) {
                    c[mEnd].toDoubleOrNull()?.let { kwEnd ->
                        val vw = (r.emitMs - kwEnd).coerceAtLeast(0.0)
                        baseMswcVad.add(vw)
                        baseMswcTot.add(40.0 + vw + r.totalEvalMs)
                        baseEncMs.add(r.encoderUs / 1000.0)
                        baseTrMs.add(r.transducerUs / 1000.0)
                    }
                }
            }
            for (line in rincoLines.drop(1)) {
                val c = line.split('\t')
                if (c[rExp] != "1") continue
                val f = File(fixDir, File(c[rWav]).name)
                if (!f.isFile) continue
                val r = runStream(baseEngine, dummyEval, readWavFloat16k(f), 1_280, useProductionEvaluator = false)
                if (r.triggered) {
                    c[rEnd].toDoubleOrNull()?.let { kwEnd ->
                        val vw = (r.emitMs - kwEnd).coerceAtLeast(0.0)
                        baseRincoVad.add(vw)
                        baseRincoTot.add(40.0 + vw + r.totalEvalMs)
                    }
                }
            }
            for ((_, pcm) in interruptedPos) {
                if (runStream(baseEngine, dummyEval, pcm, 1_280, useProductionEvaluator = false).triggered) baseInterrupted++
            }
        }

        // 2. Run ACTUAL v1.2.1 PRODUCTION ENGINE & EVALUATOR
        ZipformerKwsEngine(modelDir, numThreads = ZipformerKwsEngine.recommendedEncoderThreads(), enableLowLatencyProbes = true).use { prodEngine ->
            val evaluator = ProductionSegmentEvaluator(prodEngine, RecognitionProfile.V50_RDEV)
            repeat(2) { runStream(prodEngine, evaluator, readWavFloat16k(phoneWavs.first()), 512) }

            // 2a. phone_0
            var phoneExcl18 = 0; var phone18 = 0
            for (w in phoneWavs) {
                val r = runStream(prodEngine, evaluator, readWavFloat16k(w), 512)
                if (w.nameWithoutExtension == "12-18") { if (r.triggered) phone18++ } else { if (r.triggered) phoneExcl18++ }
            }
            assertEquals("phone_0 excl 12-18", 8, phoneExcl18)
            assertEquals("phone_0 disputed 12-18", 0, phone18)

            // 2b. RINCO (full 21 pos + 62 neg incl. sarcasm) + latency
            var rTp = 0; var rPos = 0; var rFp = 0; var rNeg = 0
            for (line in rincoLines.drop(1)) {
                val c = line.split('\t')
                val exp = c[rExp] == "1"
                val f = File(fixDir, File(c[rWav]).name)
                if (!f.isFile) continue
                val r = runStream(prodEngine, evaluator, readWavFloat16k(f), 512)
                if (exp) {
                    rPos++
                    if (r.triggered) {
                        rTp++
                        pathCounts[r.path] = (pathCounts[r.path] ?: 0) + 1
                        c[rEnd].toDoubleOrNull()?.let { kwEnd ->
                            val vw = (r.emitMs - kwEnd).coerceAtLeast(0.0)
                            v121RincoVad.add(vw)
                            v121RincoTot.add(16.0 + vw + r.totalEvalMs)
                        }
                    }
                } else { rNeg++; if (r.triggered) rFp++ }
            }
            val sarcLines = File(research, "corpora/rinco-sarcasm-negative-eval.tsv").readLines(Charsets.UTF_8).filter { it.isNotBlank() }
            val sh = sarcLines.first().removePrefix("\uFEFF").split('\t')
            val sWav = sh.indexOf("wav")
            var sarcFp = 0
            for (line in sarcLines.drop(1)) {
                val f = File(fixDir, File(line.split('\t')[sWav]).name)
                if (f.isFile && runStream(prodEngine, evaluator, readWavFloat16k(f), 512).triggered) sarcFp++
            }
            assertEquals("RINCO TP", 21, rTp)
            assertEquals("RINCO FP", 0, rFp + sarcFp)

            // 2c. MSWC holdout (318 clips) + latency
            var mhTp = 0; var mhPos = 0; var mhFp = 0; var mhNeg = 0
            for (line in mswcLines.drop(1)) {
                val c = line.split('\t')
                val exp = c[mExp] == "1"
                val f = File(mswcFixDir, File(c[mWav]).name)
                if (!f.isFile) continue
                val r = runStream(prodEngine, evaluator, readWavFloat16k(f), 512)
                if (exp) {
                    mhPos++
                    if (r.triggered) {
                        mhTp++
                        pathCounts[r.path] = (pathCounts[r.path] ?: 0) + 1
                        c[mEnd].toDoubleOrNull()?.let { kwEnd ->
                            val vw = (r.emitMs - kwEnd).coerceAtLeast(0.0)
                            v121MswcVad.add(vw)
                            v121MswcTot.add(16.0 + vw + r.totalEvalMs)
                            v121FbankMs.add(r.fbankUs / 1000.0)
                            v121EncMs.add(r.encoderUs / 1000.0)
                            v121KwsMs.add(r.kwsUs / 1000.0)
                            v121TrMs.add(r.transducerUs / 1000.0)
                        }
                    }
                } else { mhNeg++; if (r.triggered) mhFp++ }
            }
            assertTrue("MSWC holdout TP must not regress (got $mhTp/$mhPos)", mhTp >= 73)
            assertTrue("MSWC holdout FP must not regress (got $mhFp/$mhNeg)", mhFp <= 6)

            // 2d. MSWC transforms (64 clips)
            val trLines = File(research, "corpora/mswc-transform-eval.tsv").readLines(Charsets.UTF_8).filter { it.isNotBlank() }
            val th = trLines.first().removePrefix("\uFEFF").split('\t')
            val tExp = th.indexOf("expected"); val tWav = th.indexOf("wav")
            var trTp = 0; var trPos = 0; var trFp = 0; var trNeg = 0
            for (line in trLines.drop(1)) {
                val c = line.split('\t')
                val exp = c[tExp] == "1"
                val f = File(fixDir, File(c[tWav]).name)
                if (!f.isFile) continue
                val r = runStream(prodEngine, evaluator, readWavFloat16k(f), 512)
                if (exp) { trPos++; if (r.triggered) trTp++ } else { trNeg++; if (r.triggered) trFp++ }
            }
            assertTrue("MSWC transforms TP >= 27 (got $trTp/$trPos)", trTp >= 27)
            assertTrue("MSWC transforms FP <= 3 (got $trFp/$trNeg)", trFp <= 3)

            // 2e. Focused hard-negative «не» (pitch, speed, volume, intonation) + confusables (нету, long-netu, интернет, монета, планета, не знаю)
            fun resample(pcm: FloatArray, rate: Double): FloatArray {
                val n = (pcm.size / rate).toInt().coerceAtLeast(160)
                return FloatArray(n) { i ->
                    val s = i * rate; val i0 = s.toInt().coerceIn(0, pcm.lastIndex); val i1 = min(i0 + 1, pcm.lastIndex)
                    val a = (s - i0).toFloat(); pcm[i0] * (1f - a) + pcm[i1] * a
                }
            }
            val neCases = mutableListOf<Pair<String, FloatArray>>()
            for (name in listOf("sapi-ne-r0", "sapi-ne-r-5", "sapi-ne-r-9", "sapi-ne-question-r0", "sapi-ne-question-r-5", "sapi-ne-question-r-9")) {
                File(hardDir, "$name.wav").takeIf { it.isFile }?.let { neCases.add(name to readWavFloat16k(it)) }
            }
            for (name in listOf("ne-alone", "ne-slow", "ne-question", "slow-ne", "sapi-4", "sapi-5", "sapi-6", "sapi-7", "sapi-8", "quiet-netu", "slow-netu", "long-netu-200", "long-netu-450", "long-netu-750", "long-netu-1200")) {
                File(v110Dir, "$name.wav").takeIf { it.isFile }?.let { neCases.add(name to readWavFloat16k(it)) }
            }
            for (baseName in listOf("sapi-ne-r0", "sapi-ne-question-r0", "sapi-ne-r-5")) {
                val f = File(hardDir, "$baseName.wav")
                if (!f.isFile) continue
                val b = readWavFloat16k(f)
                neCases.add("${baseName}_quiet015" to FloatArray(b.size) { (b[it] * 0.15f).coerceIn(-1f, 1f) })
                neCases.add("${baseName}_loud160" to FloatArray(b.size) { (b[it] * 1.6f).coerceIn(-1f, 1f) })
                neCases.add("${baseName}_lowPitch080" to resample(b, 0.80))
                neCases.add("${baseName}_highPitch125" to resample(b, 1.25))
            }
            var neFp = 0
            val neFpNames = mutableListOf<String>()
            for ((label, pcm) in neCases) {
                if (runStream(prodEngine, evaluator, pcm, 512).triggered) {
                    neFp++
                    neFpNames.add(label)
                }
            }
            assertEquals("Hard-negative «не» & confusables FP must be 0: $neFpNames", 0, neFp)

            // 2f. Interrupted vowel «не-е-е-ет» (25 cases)
            var v121Interrupted = 0
            for ((_, pcm) in interruptedPos) {
                if (runStream(prodEngine, evaluator, pcm, 512).triggered) v121Interrupted++
            }
            assertTrue("Interrupted vowel must improve over baseline ($baseInterrupted -> $v121Interrupted)", v121Interrupted > baseInterrupted)

            // 2g. Dialogs negatives (check 0/125 FP!)
            val dLines = File(research, "corpora/dialogs-eval.tsv").readLines(Charsets.UTF_8).filter { it.isNotBlank() }
            val dh = dLines.first().removePrefix("\uFEFF").split('\t')
            val dExp = dh.indexOf("expected"); val dWav = dh.indexOf("wav")
            var dlgFp = 0; var dlgNeg = 0
            val dlgFpNames = mutableListOf<String>()
            for (line in dLines.drop(1)) {
                val c = line.split('\t')
                if (c[dExp] == "1") continue
                val f = File(fixDir, File(c[dWav]).name)
                if (!f.isFile) continue
                dlgNeg++
                val r = runStream(prodEngine, evaluator, readWavFloat16k(f), 512)
                if (r.triggered) { dlgFp++; dlgFpNames.add("${f.name}(${r.path})") }
            }

            baseMswcVad.sort(); baseMswcTot.sort(); baseRincoVad.sort(); baseRincoTot.sort()
            baseEncMs.sort(); baseTrMs.sort()
            v121MswcVad.sort(); v121MswcTot.sort(); v121RincoVad.sort(); v121RincoTot.sort()
            v121FbankMs.sort(); v121EncMs.sort(); v121KwsMs.sort(); v121TrMs.sort()

            println("V121_BENCHMARK_SUMMARY:")
            println("  BEFORE_v120 mswc_vad_ms:  p50=%.1f p90=%.1f p95=%.1f | mswc_tot_ms:  p50=%.1f p95=%.1f".format(
                percentile(baseMswcVad, 0.5), percentile(baseMswcVad, 0.9), percentile(baseMswcVad, 0.95),
                percentile(baseMswcTot, 0.5), percentile(baseMswcTot, 0.95),
            ))
            println("  AFTER_v121  mswc_vad_ms:  p50=%.1f p90=%.1f p95=%.1f | mswc_tot_ms:  p50=%.1f p95=%.1f".format(
                percentile(v121MswcVad, 0.5), percentile(v121MswcVad, 0.9), percentile(v121MswcVad, 0.95),
                percentile(v121MswcTot, 0.5), percentile(v121MswcTot, 0.95),
            ))
            println("  BEFORE_v120 rinco_vad_ms: p50=%.1f p90=%.1f p95=%.1f | rinco_tot_ms: p50=%.1f p95=%.1f".format(
                percentile(baseRincoVad, 0.5), percentile(baseRincoVad, 0.9), percentile(baseRincoVad, 0.95),
                percentile(baseRincoTot, 0.5), percentile(baseRincoTot, 0.95),
            ))
            println("  AFTER_v121  rinco_vad_ms: p50=%.1f p90=%.1f p95=%.1f | rinco_tot_ms: p50=%.1f p95=%.1f".format(
                percentile(v121RincoVad, 0.5), percentile(v121RincoVad, 0.9), percentile(v121RincoVad, 0.95),
                percentile(v121RincoTot, 0.5), percentile(v121RincoTot, 0.95),
            ))
            println("  STAGES_v121_ms: fbank_p50=%.2f enc_p50=%.2f(base=%.2f) kws_p50=%.2f tr_p50=%.2f(base=%.2f) paths=%s".format(
                percentile(v121FbankMs, 0.5),
                percentile(v121EncMs, 0.5), percentile(baseEncMs, 0.5),
                percentile(v121KwsMs, 0.5),
                percentile(v121TrMs, 0.5), percentile(baseTrMs, 0.5),
                pathCounts,
            ))
            println("  REGRESSION_v121: phone_0=$phoneExcl18/9(12-18=$phone18/1) rinco=$rTp/$rPos(FP=${rFp + sarcFp}/${rNeg + 2}) mswc_holdout=$mhTp/$mhPos(FP=$mhFp/$mhNeg) mswc_tr=$trTp/$trPos(FP=$trFp/$trNeg) dialogs_neg_FP=$dlgFp/$dlgNeg$dlgFpNames hard_ne_FP=$neFp/${neCases.size} interrupted=$baseInterrupted->$v121Interrupted/${interruptedPos.size}")

            assertEquals("Dialogs negative FP must stay 0: $dlgFpNames", 0, dlgFp)
            // Assert clear latency improvement across both isolated (MSWC) and prosody/sentence (RINCO) suites!
            assertTrue(
                "MSWC p50 total latency should drop by >= 100 ms (${percentile(baseMswcTot, 0.5)} -> ${percentile(v121MswcTot, 0.5)})",
                percentile(v121MswcTot, 0.5) < percentile(baseMswcTot, 0.5) - 100.0,
            )
            assertTrue(
                "MSWC p95 total latency should drop by >= 250 ms (${percentile(baseMswcTot, 0.95)} -> ${percentile(v121MswcTot, 0.95)})",
                percentile(v121MswcTot, 0.95) < percentile(baseMswcTot, 0.95) - 250.0,
            )
            assertTrue(
                "RINCO p50 total latency should drop by >= 100 ms (${percentile(baseRincoTot, 0.5)} -> ${percentile(v121RincoTot, 0.5)})",
                percentile(v121RincoTot, 0.5) < percentile(baseRincoTot, 0.5) - 100.0,
            )
            assertTrue(
                "RINCO p95 total latency should drop by >= 500 ms (${percentile(baseRincoTot, 0.95)} -> ${percentile(v121RincoTot, 0.95)})",
                percentile(v121RincoTot, 0.95) < percentile(baseRincoTot, 0.95) - 500.0,
            )
        }
    }
}
