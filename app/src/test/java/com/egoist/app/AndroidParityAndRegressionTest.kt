package com.egoist.app

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipInputStream
import kotlin.math.abs
import kotlin.math.sqrt
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.tukaani.xz.XZInputStream

/**
 * End-to-end Android/Kotlin vs Python Phase 2 numerical parity & regression verification.
 *
 * Uses the ACTUAL packaged `app/src/main/assets/egoist-kws-ru-v1.zip.xz`, actual Kotlin
 * [KaldiFbank], [QuietTolerantVad], [MultiScaleKwsHead], [ZipformerKwsEngine], and
 * [RecognitionPolicy] executing on real ONNX Runtime 1.32.0.
 */
class AndroidParityAndRegressionTest {
    @get:Rule
    val temp = TemporaryFolder()

    private fun projectRoot(): File {
        val cwd = File(System.getProperty("user.dir") ?: ".")
        return if (File(cwd, "app/src/main/assets").isDirectory) cwd else cwd.parentFile
    }

    private fun extractPackagedBundle(): File {
        val asset = File(projectRoot(), "app/src/main/assets/${ZipformerKwsEngine.BUNDLE_NAME}.zip.xz")
        assertTrue("Missing packaged model asset: ${asset.absolutePath}", asset.isFile)
        val outDir = temp.newFolder(ZipformerKwsEngine.BUNDLE_NAME)
        asset.inputStream().buffered().use { compressed ->
            ZipInputStream(XZInputStream(compressed, 16 * 1024).buffered()).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    val rel = entry.name.removePrefix("${ZipformerKwsEngine.BUNDLE_NAME}/")
                    if (rel.isEmpty()) continue
                    val target = File(outDir, rel).canonicalFile
                    require(target.toPath().startsWith(outDir.canonicalFile.toPath()))
                    if (entry.isDirectory) target.mkdirs()
                    else {
                        target.parentFile?.mkdirs()
                        target.outputStream().buffered().use { zip.copyTo(it) }
                    }
                }
            }
        }
        assertTrue("Extracted model incomplete", ZipformerKwsEngine.hasCompleteModel(outDir))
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

    private fun runVadFile(engine: ZipformerKwsEngine, pcm: FloatArray, probsOut: MutableList<Float>? = null): List<VadSegment> {
        engine.resetVad()
        val tailPad = 16_000 * 800 / 1000 // min_silence (0.30s) + 0.50s
        val totalLen = pcm.size + tailPad
        val padRem = (QuietTolerantVad.WINDOW - (totalLen % QuietTolerantVad.WINDOW)) % QuietTolerantVad.WINDOW
        val padded = pcm.copyOf(totalLen + padRem)
        val segs = mutableListOf<VadSegment>()
        // Feed in 80 ms chunks (1280 samples) just like Android AudioRecord!
        val step = 1_280
        var off = 0
        while (off < padded.size) {
            val end = minOf(off + step, padded.size)
            val chunk = padded.copyOfRange(off, end)
            segs.addAll(engine.acceptVad(chunk, chunk.size, probsOut))
            off = end
        }
        segs.addAll(engine.flushVadPending())
        if (segs.isEmpty() && pcm.size >= QuietTolerantVad.MIN_DECODE_SAMPLES) {
            var pwr = 0.0
            for (v in pcm) pwr += v * v
            if (sqrt(pwr / pcm.size) >= 0.003) {
                segs.add(VadSegment(pcm, 0L, pcm.size.toLong(), pcm.size.toLong()))
            }
        }
        return segs
    }

    @Test
    fun packagedBundleExtractsAndRunsCleanlyOnAnyClone() {
        val modelDir = extractPackagedBundle()
        ZipformerKwsEngine(modelDir, numThreads = 2, enableLowLatencyProbes = true).use { engine ->
            val silence = FloatArray(16_000)
            assertEquals(0, engine.acceptVad(silence).size)
            val eval = engine.evaluateSegment(FloatArray(8_000), RecognitionProfile.V50_RDEV)
            assertTrue(eval != null && !eval.decision.triggered)
        }
    }

    @Test
    fun packagedAssetMatchesPythonPhase2NumericalParityAcrossAll23GoldenClips() {
        val goldenFile = File(projectRoot(), "outputs/recognition/research/results/parity_golden.json")
        assumeTrue("Dev parity golden file absent; skipping dev parity check", goldenFile.isFile)

        val modelDir = extractPackagedBundle()
        val golden = JSONObject(goldenFile.readText(Charsets.UTF_8))
        val expectedThr = golden.getDouble("kws_dev_threshold").toFloat()
        val clips = golden.getJSONArray("clips")

        ZipformerKwsEngine(modelDir, numThreads = 2).use { engine ->
            assertEquals(expectedThr, engine.kwsHead.devThreshold, 1e-6f)

            var maxVadDiff = 0.0
            var maxFbankMeanDiff = 0.0
            var maxFbankSampleDiff = 0.0
            var maxEncMeanDiff = 0.0
            var maxKwsDiff = 0.0
            var exactTranscripts = 0
            var totalSegs = 0

            for (i in 0 until clips.length()) {
                val clip = clips.getJSONObject(i)
                val id = clip.getString("id")
                val wav = File(clip.getString("wav"))
                assertTrue("Missing golden wav $wav", wav.isFile)
                val pcm = readWavFloat16k(wav)
                val probs = mutableListOf<Float>()
                val segs = runVadFile(engine, pcm, probs)

                assertEquals("$id vad_frames", clip.getInt("vad_frames"), probs.size)
                val vadMax = probs.maxOrNull()?.toDouble() ?: 0.0
                val vadMean = if (probs.isNotEmpty()) probs.map { it.toDouble() }.average() else 0.0
                maxVadDiff = maxOf(maxVadDiff, abs(vadMax - clip.getDouble("vad_prob_max")))
                maxVadDiff = maxOf(maxVadDiff, abs(vadMean - clip.getDouble("vad_prob_mean")))
                assertEquals("$id vad_prob_max", clip.getDouble("vad_prob_max"), vadMax, 1e-3)

                val expSegs = clip.getJSONArray("segs")
                assertEquals("$id segment count", expSegs.length(), segs.size)

                var hit50 = false
                var hit65 = false
                for (sIdx in 0 until segs.size) {
                    val seg = segs[sIdx]
                    val expSeg = expSegs.getJSONObject(sIdx)
                    totalSegs++
                    assertEquals("$id seg#$sIdx len", expSeg.getInt("seg_len"), seg.pcm.size)

                    // 1. KaldiFbank parity
                    val fb = KaldiFbank.compute(seg.pcm)
                    val expShape = expSeg.getJSONArray("fbank_shape")
                    assertEquals("$id seg#$sIdx fbank frames", expShape.getInt(0), fb.numFrames)
                    val fbMean = fb.data.map { it.toDouble() }.average()
                    maxFbankMeanDiff = maxOf(maxFbankMeanDiff, abs(fbMean - expSeg.getDouble("fbank_mean")))
                    assertEquals("$id seg#$sIdx fbank_mean", expSeg.getDouble("fbank_mean"), fbMean, 1e-3)
                    val expS5 = expSeg.getJSONArray("fbank_sample5")
                    val rowIdx = minOf(5, fb.numFrames - 1)
                    for (k in 0 until 5) {
                        val diff = abs(fb.data[rowIdx * 80 + k].toDouble() - expS5.getDouble(k))
                        maxFbankSampleDiff = maxOf(maxFbankSampleDiff, diff)
                        assertEquals("$id seg#$sIdx fbank[$rowIdx,$k]", expS5.getDouble(k), fb.data[rowIdx * 80 + k].toDouble(), 1e-3)
                    }

                    // 2. Shared Encoder + KWS Head + Transducer parity
                    var capturedEncMean = 0.0
                    val eval50 = requireNotNull(engine.evaluateSegment(seg.pcm, RecognitionProfile.V50_RDEV) { flat, frames ->
                        capturedEncMean = flat.take(frames * 512).map { it.toDouble() }.average()
                    })
                    assertEquals("$id seg#$sIdx enc_T", expSeg.getInt("enc_T"), eval50.encoderFrames)
                    maxEncMeanDiff = maxOf(maxEncMeanDiff, abs(capturedEncMean - expSeg.getDouble("enc_mean")))
                    assertEquals("$id seg#$sIdx enc_mean", expSeg.getDouble("enc_mean"), capturedEncMean, 5e-3)

                    val kwsDiff = abs(eval50.kwsScore.maxProb.toDouble() - expSeg.getDouble("kws_p_max"))
                    maxKwsDiff = maxOf(maxKwsDiff, kwsDiff)
                    assertEquals("$id seg#$sIdx kws_p_max", expSeg.getDouble("kws_p_max"), eval50.kwsScore.maxProb.toDouble(), 2e-2)

                    val expTxt = expSeg.getString("txt")
                    assertEquals("$id seg#$sIdx transcript", expTxt, eval50.transcript)
                    exactTranscripts++

                    val dec65 = RecognitionPolicy.decide(eval50.transcript, eval50.kwsScore.maxProb, RecognitionProfile.V65)
                    assertEquals("$id seg#$sIdx hit_v50", expSeg.getBoolean("hit_v50"), eval50.decision.triggered)
                    assertEquals("$id seg#$sIdx hit_v65", expSeg.getBoolean("hit_v65"), dec65.triggered)
                    if (eval50.decision.triggered) hit50 = true
                    if (dec65.triggered) hit65 = true
                }
                assertEquals("$id clip hit_v50", clip.getBoolean("hit_v50"), hit50)
                assertEquals("$id clip hit_v65", clip.getBoolean("hit_v65"), hit65)
            }

            println(
                "PARITY_OK clips=${clips.length()} segs=$totalSegs exactTranscripts=$exactTranscripts/$totalSegs " +
                    "maxVadDiff=${"%.6f".format(maxVadDiff)} maxFbankMeanDiff=${"%.6f".format(maxFbankMeanDiff)} " +
                    "maxFbankSampleDiff=${"%.6f".format(maxFbankSampleDiff)} maxEncMeanDiff=${"%.6f".format(maxEncMeanDiff)} " +
                    "maxKwsDiff=${"%.6f".format(maxKwsDiff)}"
            )
        }
    }

    @Test
    fun focusedRecognitionRegressionReproducesPhase2PhoneRincoAndTransforms() {
        val research = File(projectRoot(), "outputs/recognition/research")
        val phoneDir = File(projectRoot(), "outputs/recognition/v1.1.1/decoded-phone")
        assumeTrue("Dev research corpora absent; skipping regression test", research.isDirectory && phoneDir.isDirectory)

        val modelDir = extractPackagedBundle()
        ZipformerKwsEngine(modelDir, numThreads = 2).use { engine ->
            // 1. User phone recordings (explicitly separating disputed 12-18)
            var phoneExcl18 = 0
            var phone18 = 0
            for (wav in phoneDir.listFiles { f -> f.extension == "wav" }!!.sortedBy { it.name }) {
                val pcm = readWavFloat16k(wav)
                val hit = runVadFile(engine, pcm).any { seg ->
                    engine.evaluateSegment(seg.pcm, RecognitionProfile.V50_RDEV)?.decision?.triggered == true
                }
                if (wav.nameWithoutExtension == "12-18") {
                    if (hit) phone18++
                } else {
                    if (hit) phoneExcl18++
                }
            }
            assertEquals("phone_0 excl 12-18 (known miss: 12-21)", 8, phoneExcl18)
            assertEquals("phone_0 disputed 12-18", 0, phone18)

            // 2. RINCO prosody + lengthenings + sarcasm negatives (21 pos / 62 neg)
            val rincoStats = evalTsv(engine, File(research, "corpora/rinco-prosody-eval.tsv"), File(research, "corpora/fixtures"))
            val sarcStats = evalTsv(engine, File(research, "corpora/rinco-sarcasm-negative-eval.tsv"), File(research, "corpora/fixtures"))
            assertEquals("RINCO TP (21/21)", 21, rincoStats.tp)
            assertEquals("RINCO FP (0/60)", 0, rincoStats.fp)
            assertEquals("RINCO sarcasm FP (0/2)", 0, sarcStats.fp)

            // 3. MSWC speed/pitch transforms (32 pos / 32 neg)
            val trStats = evalTsv(engine, File(research, "corpora/mswc-transform-eval.tsv"), File(research, "corpora/fixtures"))
            assertEquals("MSWC transforms TP (27/32)", 27, trStats.tp)
            assertEquals("MSWC transforms FP (3/32)", 3, trStats.fp)

            println(
                "REGRESSION_OK phone_excl18=$phoneExcl18/9 phone_incl18=${phoneExcl18 + phone18}/10 " +
                    "rinco=${rincoStats.tp}/${rincoStats.pos} FP=${rincoStats.fp + sarcStats.fp}/${rincoStats.neg + sarcStats.neg} " +
                    "mswc_transforms=${trStats.tp}/${trStats.pos} FP=${trStats.fp}/${trStats.neg}"
            )
        }
    }

    private data class Stats(val tp: Int, val pos: Int, val fp: Int, val neg: Int)

    private fun evalTsv(engine: ZipformerKwsEngine, tsv: File, wavDir: File): Stats {
        val lines = tsv.readLines(Charsets.UTF_8).filter { it.isNotBlank() }
        val header = lines.first().removePrefix("\uFEFF").split('\t')
        val expIdx = header.indexOf("expected")
        val wavIdx = header.indexOf("wav")
        var tp = 0; var pos = 0; var fp = 0; var neg = 0
        for (line in lines.drop(1)) {
            val cols = line.split('\t')
            val expected = cols[expIdx] == "1"
            val wav = File(wavDir, File(cols[wavIdx]).name)
            val pcm = readWavFloat16k(wav)
            val hit = runVadFile(engine, pcm).any { seg ->
                engine.evaluateSegment(seg.pcm, RecognitionProfile.V50_RDEV)?.decision?.triggered == true
            }
            if (expected) { pos++; if (hit) tp++ } else { neg++; if (hit) fp++ }
        }
        return Stats(tp, pos, fp, neg)
    }
}
