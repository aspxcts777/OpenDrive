package com.opendrive.audio

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sinh
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class ConcertHallConfig(
    val enabled: Boolean = false,
    val intensity: Float = 0.55f,
    val micActive: Boolean = false
)

object ConcertHallDspController {
    private val _config = MutableStateFlow(ConcertHallConfig())
    val config: StateFlow<ConcertHallConfig> = _config.asStateFlow()

    @Volatile
    var enabled: Boolean = false
        private set

    @Volatile
    var intensity: Float = 0.55f
        private set

    @Volatile
    var micActive: Boolean = false
        private set

    val effectivelyActive: Boolean
        get() = enabled && !micActive && intensity > 0.0005f

    fun configure(enabled: Boolean, intensity: Float) {
        val clamped = intensity.coerceIn(0f, 1f)
        this.enabled = enabled
        this.intensity = clamped
        emitConfig()
    }

    /**
     * Call with `true` when microphone capture, Siri/Gemini voice input, or a phone/VoIP call
     * starts, and `false` when it ends. Preserves `enabled` and `intensity`.
     */
    fun setMicActive(active: Boolean) {
        if (this.micActive == active) return
        this.micActive = active
        emitConfig()
    }

    private fun emitConfig() {
        _config.value = ConcertHallConfig(
            enabled = enabled,
            intensity = intensity,
            micActive = micActive
        )
    }

    fun createMediaPcmFilter(): (ByteArray, Int, Int, Int, Int) -> Unit {
        val processor = ConcertHallPcmProcessor()
        return { data, offset, length, sampleRate, channels ->
            processor.processInPlace(data, offset, length, sampleRate, channels)
        }
    }
}

class ConcertHallPcmProcessor {
    private data class EqBandSpec(
        val freqHz: Double,
        val bwOctaves: Double,
        val gainDb: Double
    )

    private companion object {
        private const val FULL_SCALE = 32768.0
        private const val MAX_PCM = 32767
        private const val MIN_PCM = -32768

        private val PRE_EQ_BANDS = arrayOf(
            EqBandSpec(freqHz = 32.0, bwOctaves = 1.0, gainDb = 3.0),
            EqBandSpec(freqHz = 16384.0, bwOctaves = 1.8, gainDb = 6.5)
        )

        private val REV1_MIX_GAIN = dbToLinear(-7.0)
        private const val REV1_RT60_SEC = 1.75
        private const val REV1_HF_RATIO = 0.50

        private val REV2_MIX_GAIN = dbToLinear(-14.0)
        private const val REV2_RT60_SEC = 1.25
        private const val REV2_HF_RATIO = 0.20

        private val POST_EQ_BANDS = arrayOf(
            EqBandSpec(freqHz = 32.0, bwOctaves = 1.0, gainDb = -10.0),
            EqBandSpec(freqHz = 64.0, bwOctaves = 1.0, gainDb = -10.0),
            EqBandSpec(freqHz = 128.0, bwOctaves = 1.0, gainDb = -10.0),
            EqBandSpec(freqHz = 256.0, bwOctaves = 1.0, gainDb = -6.2),
            EqBandSpec(freqHz = 512.0, bwOctaves = 1.0, gainDb = -3.8),
            EqBandSpec(freqHz = 1024.0, bwOctaves = 1.0, gainDb = -4.3),
            EqBandSpec(freqHz = 2048.0, bwOctaves = 1.0, gainDb = -2.8),
            EqBandSpec(freqHz = 4096.0, bwOctaves = 1.0, gainDb = -1.8),
            EqBandSpec(freqHz = 8192.0, bwOctaves = 1.0, gainDb = -1.6),
            EqBandSpec(freqHz = 16384.0, bwOctaves = 1.0, gainDb = -1.1)
        )

        private const val PRE_DELAY_MS = 14.0
        private const val HALL_WET_BOOST = 3.6
        private val TRIM_GAIN = dbToLinear(4.0)
        private const val CEILING_LINEAR = 0.96

        private val REV1_DELAYS_MS = doubleArrayOf(31.19, 38.89, 46.03, 53.81, 61.73, 70.19, 78.77, 87.41)
        private val REV1_DIFF_MS = doubleArrayOf(4.19, 9.11, 15.23, 22.37)

        private val REV2_DELAYS_MS = doubleArrayOf(24.67, 32.51, 39.89, 47.59, 55.21, 62.99, 71.29, 79.63)
        private val REV2_DIFF_MS = doubleArrayOf(4.63, 10.31, 16.67, 23.81)

        private fun dbToLinear(db: Double): Double = 10.0.pow(db / 20.0)
    }

    private var currentSampleRate = 0
    private var wetMix = 0.0
    private var wetSmoothCoeff = 0.002
    private var limiterGain = 1.0

    private var preEq: Array<StereoBiquad> = emptyArray()
    private var postEq: Array<StereoBiquad> = emptyArray()

    private var reverb1: ConcertHallReverb? = null
    private var reverb2: ConcertHallReverb? = null

    private var preDelayL = DoubleArray(1)
    private var preDelayR = DoubleArray(1)
    private var preDelayIdx = 0

    fun processInPlace(
        data: ByteArray,
        offset: Int,
        length: Int,
        sampleRate: Int,
        channels: Int
    ) {
        if (length <= 0 || offset < 0 || offset + length > data.size) return
        val ch = if (channels <= 1) 1 else 2
        val bytesPerFrame = ch * 2
        val frameCount = length / bytesPerFrame
        if (frameCount <= 0) return

        val sr = sampleRate.coerceAtLeast(8000)
        val active = ConcertHallDspController.effectivelyActive
        val targetWet = if (active) ConcertHallDspController.intensity.toDouble().coerceIn(0.0, 1.0) else 0.0

        if (!active && wetMix <= 1e-6) {
            return
        }

        if (sr != currentSampleRate) {
            initForSampleRate(sr)
        }

        val rev1 = reverb1 ?: return
        val rev2 = reverb2 ?: return
        val preBands = preEq
        val postBands = postEq

        val releaseCoeff = 1.0 - exp(-1.0 / (0.045 * sr))
        val attackCoeff = 1.0 - exp(-1.0 / (0.002 * sr))

        var pos = offset
        for (i in 0 until frameCount) {
            wetMix += (targetWet - wetMix) * wetSmoothCoeff
            if (!active && wetMix <= 1e-6) {
                wetMix = 0.0
                resetStates()
                return
            }

            val inL = ((data[pos].toInt() and 0xFF) or (data[pos + 1].toInt() shl 8)).toDouble() / FULL_SCALE
            val inR = if (ch == 2) {
                ((data[pos + 2].toInt() and 0xFF) or (data[pos + 3].toInt() shl 8)).toDouble() / FULL_SCALE
            } else {
                inL
            }

            var pL = inL
            var pR = inR
            for (b in preBands.indices) {
                pL = preBands[b].processLeft(pL)
                pR = preBands[b].processRight(pR)
            }

            val tankInL = preDelayL[preDelayIdx]
            val tankInR = preDelayR[preDelayIdx]
            preDelayL[preDelayIdx] = pL
            preDelayR[preDelayIdx] = pR
            if (++preDelayIdx >= preDelayL.size) preDelayIdx = 0

            rev1.process(tankInL, tankInR)
            val wet1L = rev1.outL * REV1_MIX_GAIN
            val wet1R = rev1.outR * REV1_MIX_GAIN

            rev2.process(tankInL + wet1L * 0.7, tankInR + wet1R * 0.7)
            val wet2L = rev2.outL * REV2_MIX_GAIN
            val wet2R = rev2.outR * REV2_MIX_GAIN

            var revTailL = (wet1L + wet2L) * HALL_WET_BOOST
            var revTailR = (wet1R + wet2R) * HALL_WET_BOOST
            for (b in postBands.indices) {
                revTailL = postBands[b].processLeft(revTailL)
                revTailR = postBands[b].processRight(revTailR)
            }

            val hallScale = wetMix.pow(0.75) * 1.45
            val outSampleL = (pL + revTailL * hallScale) * TRIM_GAIN
            val outSampleR = (pR + revTailR * hallScale) * TRIM_GAIN

            val peak = max(abs(outSampleL), abs(outSampleR))
            val targetGain = if (peak > CEILING_LINEAR) CEILING_LINEAR / peak else 1.0
            limiterGain += if (targetGain < limiterGain) {
                (targetGain - limiterGain) * attackCoeff
            } else {
                (targetGain - limiterGain) * releaseCoeff
            }

            val finalL = (outSampleL * limiterGain * FULL_SCALE).roundToInt().coerceIn(MIN_PCM, MAX_PCM)
            data[pos] = (finalL and 0xFF).toByte()
            data[pos + 1] = ((finalL ushr 8) and 0xFF).toByte()

            if (ch == 2) {
                val finalR = (outSampleR * limiterGain * FULL_SCALE).roundToInt().coerceIn(MIN_PCM, MAX_PCM)
                data[pos + 2] = (finalR and 0xFF).toByte()
                data[pos + 3] = ((finalR ushr 8) and 0xFF).toByte()
            }

            pos += bytesPerFrame
        }
    }

    private fun initForSampleRate(sampleRate: Int) {
        currentSampleRate = sampleRate
        wetSmoothCoeff = 1.0 - exp(-1.0 / (0.020 * sampleRate))
        limiterGain = 1.0

        preEq = Array(PRE_EQ_BANDS.size) { idx ->
            val s = PRE_EQ_BANDS[idx]
            StereoBiquad.peaking(sampleRate, s.freqHz, s.bwOctaves, s.gainDb)
        }
        postEq = Array(POST_EQ_BANDS.size) { idx ->
            val s = POST_EQ_BANDS[idx]
            StereoBiquad.peaking(sampleRate, s.freqHz, s.bwOctaves, s.gainDb)
        }

        reverb1 = ConcertHallReverb(sampleRate, REV1_DELAYS_MS, REV1_DIFF_MS, REV1_RT60_SEC, REV1_HF_RATIO)
        reverb2 = ConcertHallReverb(sampleRate, REV2_DELAYS_MS, REV2_DIFF_MS, REV2_RT60_SEC, REV2_HF_RATIO)

        val preDelaySamples = (sampleRate * PRE_DELAY_MS / 1000.0).roundToInt().coerceAtLeast(1)
        preDelayL = DoubleArray(preDelaySamples)
        preDelayR = DoubleArray(preDelaySamples)
        preDelayIdx = 0
    }

    private fun resetStates() {
        limiterGain = 1.0
        for (b in preEq) b.reset()
        for (b in postEq) b.reset()
        reverb1?.reset()
        reverb2?.reset()
        preDelayL.fill(0.0)
        preDelayR.fill(0.0)
        preDelayIdx = 0
    }

    private class StereoBiquad(
        private val b0: Double,
        private val b1: Double,
        private val b2: Double,
        private val a1: Double,
        private val a2: Double
    ) {
        private var z1L = 0.0
        private var z2L = 0.0
        private var z1R = 0.0
        private var z2R = 0.0

        fun processLeft(x: Double): Double {
            val y = b0 * x + z1L
            z1L = b1 * x - a1 * y + z2L
            z2L = b2 * x - a2 * y
            return y
        }

        fun processRight(x: Double): Double {
            val y = b0 * x + z1R
            z1R = b1 * x - a1 * y + z2R
            z2R = b2 * x - a2 * y
            return y
        }

        fun reset() {
            z1L = 0.0; z2L = 0.0; z1R = 0.0; z2R = 0.0
        }

        companion object {
            fun peaking(sampleRate: Int, freqHz: Double, bwOctaves: Double, gainDb: Double): StereoBiquad {
                val f = freqHz.coerceIn(10.0, sampleRate * 0.45)
                val a = 10.0.pow(gainDb / 40.0)
                val w0 = 2.0 * PI * f / sampleRate
                val cosW0 = cos(w0)
                val sinW0 = sin(w0).coerceAtLeast(1e-8)
                val alpha = sinW0 * sinh((ln(2.0) / 2.0) * bwOctaves * (w0 / sinW0))
                val a0 = 1.0 + alpha / a
                return StereoBiquad(
                    b0 = (1.0 + alpha * a) / a0,
                    b1 = (-2.0 * cosW0) / a0,
                    b2 = (1.0 - alpha * a) / a0,
                    a1 = (-2.0 * cosW0) / a0,
                    a2 = (1.0 - alpha / a) / a0
                )
            }
        }
    }

    private class ConcertHallReverb(
        sampleRate: Int,
        delayMs: DoubleArray,
        diffMs: DoubleArray,
        rt60Sec: Double,
        hfRatio: Double
    ) {
        private val lines = delayMs.size
        private val buffers = Array(lines) { i ->
            DoubleArray((sampleRate * delayMs[i] / 1000.0).roundToInt().coerceAtLeast(16))
        }
        private val idx = IntArray(lines)
        private val gain = DoubleArray(lines)
        private val damp = DoubleArray(lines)
        private val lp = DoubleArray(lines)
        private val taps = DoubleArray(lines)

        private val diffL = Array(diffMs.size) { i ->
            AllpassDiffuser((sampleRate * diffMs[i] / 1000.0).roundToInt().coerceAtLeast(4), 0.68)
        }
        private val diffR = Array(diffMs.size) { i ->
            AllpassDiffuser((sampleRate * (diffMs[i] + 0.53) / 1000.0).roundToInt().coerceAtLeast(4), 0.68)
        }

        var outL = 0.0
            private set
        var outR = 0.0
            private set

        init {
            val safeHf = hfRatio.coerceIn(0.05, 1.0)
            for (i in 0 until lines) {
                val loopSec = buffers[i].size.toDouble() / sampleRate
                val gDc = 10.0.pow(-3.0 * loopSec / rt60Sec)
                val gHf = 10.0.pow(-3.0 * loopSec / (rt60Sec * safeHf))
                val ratio = (gHf / gDc).coerceIn(0.01, 0.999)
                gain[i] = gDc
                damp[i] = (1.0 - ratio) / (1.0 + ratio)
            }
        }

        fun process(inL: Double, inR: Double) {
            var sL = inL
            var sR = inR
            for (d in diffL) sL = d.process(sL)
            for (d in diffR) sR = d.process(sR)

            for (i in 0 until lines) {
                val buf = buffers[i]
                val p = idx[i]
                val raw = buf[p] * gain[i]
                val dCoeff = damp[i]
                val y = (1.0 - dCoeff) * raw + dCoeff * lp[i]
                lp[i] = y
                taps[i] = y
            }

            outL = (taps[0] + taps[2] - taps[4] - taps[6]) * 0.75
            outR = (taps[1] - taps[3] + taps[5] - taps[7]) * 0.75

            val h = taps
            for (i in 0 until 8 step 2) {
                val a = h[i]; val b = h[i + 1]
                h[i] = a + b; h[i + 1] = a - b
            }
            for (i in 0 until 8 step 4) {
                for (j in 0 until 2) {
                    val a = h[i + j]; val b = h[i + j + 2]
                    h[i + j] = a + b; h[i + j + 2] = a - b
                }
            }
            for (j in 0 until 4) {
                val a = h[j]; val b = h[j + 4]
                h[j] = (a + b) * INV_SQRT8; h[j + 4] = (a - b) * INV_SQRT8
            }

            for (i in 0 until lines) {
                val inj = if (i % 2 == 0) sL * 0.45 else sR * 0.45
                val buf = buffers[i]
                val p = idx[i]
                buf[p] = (inj + h[i]).coerceIn(-1.5, 1.5)
                idx[i] = if (p + 1 >= buf.size) 0 else p + 1
            }
        }

        fun reset() {
            outL = 0.0; outR = 0.0
            for (i in 0 until lines) {
                buffers[i].fill(0.0)
                idx[i] = 0; lp[i] = 0.0; taps[i] = 0.0
            }
            for (d in diffL) d.reset()
            for (d in diffR) d.reset()
        }

        private companion object {
            private const val INV_SQRT8 = 0.35355339059327373
        }
    }

    private class AllpassDiffuser(size: Int, private val g: Double) {
        private val buf = DoubleArray(size)
        private var pos = 0

        fun process(x: Double): Double {
            val d = buf[pos]
            val v = x + d * g
            buf[pos] = v
            pos = if (pos + 1 >= buf.size) 0 else pos + 1
            return d - v * g
        }

        fun reset() {
            buf.fill(0.0); pos = 0
        }
    }
}