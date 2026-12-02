package com.egoist.app

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.exp
import kotlin.math.sqrt
import kotlin.math.tanh

internal data class KwsScore(
    val maxProb: Float,
    val peakFrame: Int,
)

/**
 * Compact Multi-Scale Dilated Conv1D Acoustic KWS Head (89,313 fp32 params, 357 KB)
 * operating directly on the frozen 512-dim Russian Zipformer2 encoder output [T, 512].
 *
 * Exact mathematical parity with Phase 2 reference `train_kws_head.py`.
 */
internal class MultiScaleKwsHead private constructor(
    private val dIn: Int,
    private val dProj: Int,
    private val dBr: Int,
    private val dMid: Int,
    private val kDw: Int,
    private val dilations: IntArray,
    val devThreshold: Float,
    private val lnG: FloatArray,
    private val lnB: FloatArray,
    private val w1: FloatArray,
    private val b1: FloatArray,
    private val dw: Array<FloatArray>,
    private val pw: Array<FloatArray>,
    private val pb: Array<FloatArray>,
    private val w3: FloatArray,
    private val b3: FloatArray,
    private val w4: FloatArray,
    private val b4: Float,
) {
    private val dCat = dBr * dilations.size

    fun score(encoderOut: FloatArray, numFrames: Int): KwsScore {
        if (numFrames <= 0) return KwsScore(0f, 0)
        require(encoderOut.size >= numFrames * dIn)

        // 1. LayerNorm(512) -> Linear(512 -> 96) + GELU
        val z1 = FloatArray(numFrames * dProj)
        val normBuf = FloatArray(dIn)
        for (t in 0 until numFrames) {
            val rowOff = t * dIn
            var sum = 0.0
            for (i in 0 until dIn) sum += encoderOut[rowOff + i]
            val mean = (sum / dIn).toFloat()
            var varSum = 0.0
            for (i in 0 until dIn) {
                val d = encoderOut[rowOff + i] - mean
                varSum += d * d
            }
            val invStd = (1.0 / sqrt(varSum / dIn + 1e-5)).toFloat()
            for (i in 0 until dIn) {
                normBuf[i] = (encoderOut[rowOff + i] - mean) * invStd * lnG[i] + lnB[i]
            }
            val outOff = t * dProj
            b1.copyInto(z1, outOff)
            for (i in 0 until dIn) {
                val xv = normBuf[i]
                val wRow = i * dProj
                for (j in 0 until dProj) {
                    z1[outOff + j] += xv * w1[wRow + j]
                }
            }
            for (j in 0 until dProj) {
                z1[outOff + j] = gelu(z1[outOff + j])
            }
        }

        // 2. Multi-scale parallel depthwise-separable dilated Conv1D bank + Concat + GELU
        val cat = FloatArray(numFrames * dCat)
        val dwRow = FloatArray(dProj)
        val halfK = kDw / 2
        for (bIdx in dilations.indices) {
            val d = dilations[bIdx]
            val half = halfK * d
            val dwB = dw[bIdx]
            val pwB = pw[bIdx]
            val pbB = pb[bIdx]
            val catColOff = bIdx * dBr

            for (t in 0 until numFrames) {
                dwRow.fill(0f)
                for (k in 0 until kDw) {
                    val srcT = t + k * d - half
                    if (srcT in 0 until numFrames) {
                        val zOff = srcT * dProj
                        val dwOff = k * dProj
                        for (c in 0 until dProj) {
                            dwRow[c] += z1[zOff + c] * dwB[dwOff + c]
                        }
                    }
                }
                val cOff = t * dCat + catColOff
                pbB.copyInto(cat, cOff)
                for (c in 0 until dProj) {
                    val v = dwRow[c]
                    val pwOff = c * dBr
                    for (o in 0 until dBr) {
                        cat[cOff + o] += v * pwB[pwOff + o]
                    }
                }
                for (o in 0 until dBr) {
                    cat[cOff + o] = gelu(cat[cOff + o])
                }
            }
        }

        // 3. Boundary-refinement Conv1D(k=3, 128 -> 64) + GELU -> Linear(64 -> 1) -> sigmoid
        val c3Row = FloatArray(dMid)
        var maxProb = 0f
        var peakFrame = 0
        val w3StrideK = dCat * dMid
        for (t in 0 until numFrames) {
            b3.copyInto(c3Row)
            for (k in 0 until 3) {
                val srcT = t + k - 1
                if (srcT in 0 until numFrames) {
                    val catOff = srcT * dCat
                    val w3K = k * w3StrideK
                    for (c in 0 until dCat) {
                        val v = cat[catOff + c]
                        val w3Off = w3K + c * dMid
                        for (m in 0 until dMid) {
                            c3Row[m] += v * w3[w3Off + m]
                        }
                    }
                }
            }
            var logit = b4
            for (m in 0 until dMid) {
                logit += gelu(c3Row[m]) * w4[m]
            }
            val prob = sigmoid(logit)
            if (prob > maxProb) {
                maxProb = prob
                peakFrame = t
            }
        }

        // Zero temporary activation buffers
        z1.fill(0f); cat.fill(0f); normBuf.fill(0f); dwRow.fill(0f); c3Row.fill(0f)
        return KwsScore(maxProb, peakFrame)
    }

    companion object {
        private val MAGIC = byteArrayOf('E'.code.toByte(), 'G'.code.toByte(), 'O'.code.toByte(), 'I'.code.toByte(),
            'S'.code.toByte(), 'T'.code.toByte(), 'K'.code.toByte(), 'W'.code.toByte())

        fun load(file: File): MultiScaleKwsHead = load(file.readBytes())

        fun load(bytes: ByteArray): MultiScaleKwsHead {
            val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            val magic = ByteArray(8)
            buf.get(magic)
            require(magic.contentEquals(MAGIC)) { "Invalid KWS head magic" }
            val version = buf.int
            require(version == 1) { "Unsupported KWS head version: $version" }
            val dIn = buf.int
            val dProj = buf.int
            val dBr = buf.int
            val dMid = buf.int
            val kDw = buf.int
            val nDil = buf.int
            val dilations = IntArray(nDil) { buf.int }
            val threshold = buf.float

            fun readFloats(count: Int): FloatArray = FloatArray(count) { buf.float }

            val lnG = readFloats(dIn)
            val lnB = readFloats(dIn)
            val w1 = readFloats(dIn * dProj)
            val b1 = readFloats(dProj)
            val dw = Array(nDil) { FloatArray(0) }
            val pw = Array(nDil) { FloatArray(0) }
            val pb = Array(nDil) { FloatArray(0) }
            for (i in 0 until nDil) {
                dw[i] = readFloats(kDw * dProj)
                pw[i] = readFloats(dProj * dBr)
                pb[i] = readFloats(dBr)
            }
            val dCat = dBr * nDil
            val w3 = readFloats(3 * dCat * dMid)
            val b3 = readFloats(dMid)
            val w4 = readFloats(dMid)
            val b4 = buf.float
            require(!buf.hasRemaining()) { "Trailing bytes in KWS head binary" }

            return MultiScaleKwsHead(
                dIn = dIn, dProj = dProj, dBr = dBr, dMid = dMid, kDw = kDw, dilations = dilations,
                devThreshold = threshold, lnG = lnG, lnB = lnB, w1 = w1, b1 = b1,
                dw = dw, pw = pw, pb = pb, w3 = w3, b3 = b3, w4 = w4, b4 = b4,
            )
        }

        private fun gelu(x: Float): Float {
            val xd = x.toDouble()
            val inner = 0.7978845608028654 * (xd + 0.044715 * xd * xd * xd)
            return (0.5 * xd * (1.0 + tanh(inner))).toFloat()
        }

        private fun sigmoid(x: Float): Float {
            val clamped = x.coerceIn(-30f, 30f).toDouble()
            return (1.0 / (1.0 + exp(-clamped))).toFloat()
        }
    }
}
