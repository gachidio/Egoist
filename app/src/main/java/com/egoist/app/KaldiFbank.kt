package com.egoist.app

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

/**
 * Exact Kaldi / sherpa-onnx compatible 80-dim log-mel filterbank for 16 kHz Russian Zipformer2:
 *   - 25 ms frame length (400 samples), 10 ms hop (160 samples), 512-point FFT
 *   - snip_edges = false (edge-clamped padding, numFrames = (N + 80) / 160)
 *   - per-frame DC removal, preemphasis = 0.97, Povey window (hanning^0.85)
 *   - Kaldi mel scale 1127 * ln(1 + f/700), [20 Hz .. 7600 Hz], FLT_EPSILON power floor
 */
internal object KaldiFbank {
    const val SAMPLE_RATE = 16_000
    const val NUM_MEL_BINS = 80
    private const val FRAME_LEN = 400
    private const val FRAME_SHIFT = 160
    private const val NFFT = 512
    private const val SPEC_BINS = NFFT / 2 + 1 // 257
    private const val PAD_LEFT = (FRAME_LEN - FRAME_SHIFT) / 2 // 120
    private const val PREEMPH = 0.97
    private const val ENERGY_FLOOR = 1.1920929e-7

    private val poveyWindow = DoubleArray(FRAME_LEN) { n ->
        (0.5 - 0.5 * cos(2.0 * PI * n / (FRAME_LEN - 1))).pow(0.85)
    }

    // Sparse representation of triangular mel filterbank for fast dot products.
    private val melStartBin = IntArray(NUM_MEL_BINS)
    private val melWeights = Array(NUM_MEL_BINS) { DoubleArray(0) }

    // Precomputed twiddle tables for 512-point radix-2 FFT.
    private val bitRev = IntArray(NFFT)
    private val cosTable = DoubleArray(NFFT / 2)
    private val sinTable = DoubleArray(NFFT / 2)

    init {
        val lowFreq = 20.0
        val highFreq = SAMPLE_RATE / 2.0 - 400.0 // 7600.0 Hz
        val melLo = 1127.0 * ln(1.0 + lowFreq / 700.0)
        val melHi = 1127.0 * ln(1.0 + highFreq / 700.0)
        val hzPts = DoubleArray(NUM_MEL_BINS + 2) { i ->
            val m = melLo + (melHi - melLo) * i / (NUM_MEL_BINS + 1)
            700.0 * (exp(m / 1127.0) - 1.0)
        }
        val binHz = (SAMPLE_RATE / 2.0) / (SPEC_BINS - 1)
        for (m in 0 until NUM_MEL_BINS) {
            val lo = hzPts[m]
            val c = hzPts[m + 1]
            val hi = hzPts[m + 2]
            val upDen = max(1e-8, c - lo)
            val dnDen = max(1e-8, hi - c)
            var first = -1
            var last = -1
            val row = DoubleArray(SPEC_BINS)
            for (b in 0 until SPEC_BINS) {
                val f = b * binHz
                val w = max(0.0, min((f - lo) / upDen, (hi - f) / dnDen))
                if (w > 0.0) {
                    if (first < 0) first = b
                    last = b
                    row[b] = w
                }
            }
            if (first >= 0) {
                melStartBin[m] = first
                melWeights[m] = row.copyOfRange(first, last + 1)
            }
        }

        val logN = 9 // 2^9 = 512
        for (i in 0 until NFFT) {
            var rev = 0
            var x = i
            for (b in 0 until logN) {
                rev = (rev shl 1) or (x and 1)
                x = x ushr 1
            }
            bitRev[i] = rev
        }
        for (k in 0 until NFFT / 2) {
            val angle = -2.0 * PI * k / NFFT
            cosTable[k] = cos(angle)
            sinTable[k] = sin(angle)
        }
    }

    data class Features(val data: FloatArray, val numFrames: Int)

    internal class Scratch {
        val frame = DoubleArray(FRAME_LEN)
        val re = DoubleArray(NFFT)
        val im = DoubleArray(NFFT)
        val power = DoubleArray(SPEC_BINS)
    }

    fun compute(pcm: FloatArray, scratch: Scratch = Scratch()): Features {
        val n = pcm.size
        val numFrames = (n + FRAME_SHIFT / 2) / FRAME_SHIFT
        if (n == 0 || numFrames <= 0) return Features(FloatArray(0), 0)

        val out = FloatArray(numFrames * NUM_MEL_BINS)
        val frame = scratch.frame
        val re = scratch.re
        val im = scratch.im
        val power = scratch.power
        val lastIdx = n - 1

        for (t in 0 until numFrames) {
            val origin = t * FRAME_SHIFT - PAD_LEFT
            var sum = 0.0
            for (i in 0 until FRAME_LEN) {
                val idx = (origin + i).coerceIn(0, lastIdx)
                val v = pcm[idx].toDouble()
                frame[i] = v
                sum += v
            }
            val mean = sum / FRAME_LEN
            for (i in 0 until FRAME_LEN) {
                frame[i] -= mean
            }
            for (i in FRAME_LEN - 1 downTo 1) {
                frame[i] -= PREEMPH * frame[i - 1]
            }
            frame[0] *= (1.0 - PREEMPH)

            for (i in 0 until FRAME_LEN) {
                re[i] = frame[i] * poveyWindow[i]
                im[i] = 0.0
            }
            for (i in FRAME_LEN until NFFT) {
                re[i] = 0.0
                im[i] = 0.0
            }

            fft512(re, im)

            for (b in 0 until SPEC_BINS) {
                val r = re[b]
                val q = im[b]
                power[b] = r * r + q * q
            }

            val rowOffset = t * NUM_MEL_BINS
            for (m in 0 until NUM_MEL_BINS) {
                val start = melStartBin[m]
                val w = melWeights[m]
                var e = 0.0
                for (k in w.indices) {
                    e += power[start + k] * w[k]
                }
                out[rowOffset + m] = ln(max(e, ENERGY_FLOOR)).toFloat()
            }
        }
        return Features(out, numFrames)
    }

    private fun fft512(re: DoubleArray, im: DoubleArray) {
        for (i in 0 until NFFT) {
            val j = bitRev[i]
            if (j > i) {
                val tr = re[i]; re[i] = re[j]; re[j] = tr
                val ti = im[i]; im[i] = im[j]; im[j] = ti
            }
        }
        var len = 2
        while (len <= NFFT) {
            val half = len ushr 1
            val step = NFFT / len
            var i = 0
            while (i < NFFT) {
                var tw = 0
                for (j in 0 until half) {
                    val wr = cosTable[tw]
                    val wi = sinTable[tw]
                    val u = i + j
                    val v = u + half
                    val vr = re[v] * wr - im[v] * wi
                    val vi = re[v] * wi + im[v] * wr
                    re[v] = re[u] - vr
                    im[v] = im[u] - vi
                    re[u] += vr
                    im[u] += vi
                    tw += step
                }
                i += len
            }
            len = len shl 1
        }
    }
}

/**
 * Stateful anti-aliased 3:1 decimator (48 kHz -> 16 kHz) for devices whose AudioRecord rejects 16 kHz.
 * Uses a 15-tap Hamming-windowed sinc low-pass filter (cutoff 7.2 kHz @ 48 kHz) with zero-copy state.
 */
internal class Resampler48To16 {
    private val taps = FloatArray(15)
    private val history = FloatArray(14)
    private var phase = 0

    init {
        val half = taps.size / 2
        val fc = 7200.0 / 48000.0
        var sum = 0.0
        for (i in taps.indices) {
            val n = i - half
            val sinc = if (n == 0) 2.0 * fc else sin(2.0 * PI * fc * n) / (PI * n)
            val win = 0.54 - 0.46 * cos(2.0 * PI * i / (taps.size - 1))
            val w = sinc * win
            taps[i] = w.toFloat()
            sum += w
        }
        val norm = sum.toFloat()
        for (i in taps.indices) taps[i] /= norm
    }

    fun reset() {
        history.fill(0f)
        phase = 0
    }

    fun process(pcm48k: ShortArray, length: Int): FloatArray {
        if (length <= 0) return FloatArray(0)
        val combined = FloatArray(history.size + length)
        history.copyInto(combined, 0)
        for (i in 0 until length) {
            combined[history.size + i] = pcm48k[i] / 32768f
        }
        val maxOut = (length - phase + 2) / 3
        val out = FloatArray(max(0, maxOut))
        var outIdx = 0
        var i = phase
        while (i < length) {
            var acc = 0f
            val base = i // combined[base .. base + 14]
            for (k in taps.indices) {
                acc += combined[base + k] * taps[k]
            }
            out[outIdx++] = acc
            i += 3
        }
        phase = i - length
        val keepStart = combined.size - history.size
        combined.copyInto(history, 0, keepStart, combined.size)
        combined.fill(0f)
        return if (outIdx == out.size) out else out.copyOf(outIdx)
    }
}
