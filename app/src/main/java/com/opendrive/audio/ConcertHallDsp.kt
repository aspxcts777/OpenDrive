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
import kotlin.math.sqrt
import kotlin.math.tanh
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class EqualizerPreset(val displayLabel: String) {
    FLAT("Flat"),
    BASS_BOOST("Bass Boost"),
    VOCAL_CLARITY("Vocal Clarity"),
    TREBLE_AIR("Bright / Treble"),
    V_SHAPE("Dynamic V-Shape"),
    WARM_LOUNGE("Warm Lounge"),
    ACOUSTIC_STUDIO("Acoustic Studio")
}

data class ConcertHallConfig(
    val enabled: Boolean = false,
    val intensity: Float = 0.55f,
    val micActive: Boolean = false,
    val preserveSubwoofer: Boolean = true,
    val subCutoffHz: Int = 100,
    val equalizerPreset: EqualizerPreset = EqualizerPreset.FLAT,
    val highPassCutoffHz: Int = 0,
    val lowPassCutoffHz: Int = 0
)

/**
 * Shared audio DSP controller for Apple CarPlay and Android Auto main media audio streams.
 * Coordinates:
 *  - Smoothed Concert Hall effect (Capriccio DSP 9200-inspired dual FDN + EQ with balanced gain)
 *  - Preserve Subwoofer mode (phase-accurate LR2 100 Hz crossover keeping sub-bass clean & dry)
 *  - Selectable Equalizer presets
 *  - Configurable High-Pass and Low-Pass frequency cutoffs
 *  - Mic/call clean bypass hook (`setMicActive`)
 */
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

    @Volatile
    var preserveSubwoofer: Boolean = true
        private set

    @Volatile
    var subCutoffHz: Int = 100
        private set

    @Volatile
    var equalizerPreset: EqualizerPreset = EqualizerPreset.FLAT
        private set

    @Volatile
    var highPassCutoffHz: Int = 0
        private set

    @Volatile
    var lowPassCutoffHz: Int = 0
        private set

    val concertHallActive: Boolean
        get() = enabled && !micActive && intensity > 0.0005f

    /** Kept for backward-compatible callers/tests expecting `effectivelyActive` for Concert Hall state. */
    val effectivelyActive: Boolean
        get() = concertHallActive

    val anyDspActive: Boolean
        get() = concertHallActive ||
            equalizerPreset != EqualizerPreset.FLAT ||
            highPassCutoffHz > 0 ||
            lowPassCutoffHz > 0

    fun configure(enabled: Boolean, intensity: Float) {
        val clamped = intensity.coerceIn(0f, 1f)
        this.enabled = enabled
        this.intensity = clamped
        emitConfig()
    }

    fun configureAll(
        enabled: Boolean,
        intensity: Float,
        preserveSubwoofer: Boolean = this.preserveSubwoofer,
        subCutoffHz: Int = this.subCutoffHz,
        equalizerPreset: EqualizerPreset = this.equalizerPreset,
        highPassCutoffHz: Int = this.highPassCutoffHz,
        lowPassCutoffHz: Int = this.lowPassCutoffHz
    ) {
        this.enabled = enabled
        this.intensity = intensity.coerceIn(0f, 1f)
        this.preserveSubwoofer = preserveSubwoofer
        this.subCutoffHz = subCutoffHz.coerceIn(10, 120)
        this.equalizerPreset = equalizerPreset
        this.highPassCutoffHz = highPassCutoffHz.coerceAtLeast(0)
        this.lowPassCutoffHz = lowPassCutoffHz.coerceAtLeast(0)
        emitConfig()
    }

    /**
     * Call with `true` when microphone capture, Siri/Gemini voice input, or a phone/VoIP call
     * starts, and `false` when it ends. Preserves saved DSP settings.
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
            micActive = micActive,
            preserveSubwoofer = preserveSubwoofer,
            subCutoffHz = subCutoffHz,
            equalizerPreset = equalizerPreset,
            highPassCutoffHz = highPassCutoffHz,
            lowPassCutoffHz = lowPassCutoffHz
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

        private const val SUBWOOFER_CROSSOVER_HZ = 100.0

        private val PRE_EQ_BANDS_FULL = arrayOf(
            EqBandSpec(freqHz = 32.0, bwOctaves = 1.0, gainDb = 2.0),
            EqBandSpec(freqHz = 16384.0, bwOctaves = 1.8, gainDb = 3.5)
        )

        // When subwoofer is preserved (<100 Hz stays completely dry), skip the 32 Hz bump.
        private val PRE_EQ_BANDS_NO_SUB = arrayOf(
            EqBandSpec(freqHz = 16384.0, bwOctaves = 1.8, gainDb = 3.5)
        )

        // Balanced middleground Concert Hall reverb (lush spatial hall without loudness spikes)
        private val REV1_MIX_GAIN = dbToLinear(-7.0)
        private const val REV1_RT60_SEC = 1.52
        private const val REV1_HF_RATIO = 0.48

        private val REV2_MIX_GAIN = dbToLinear(-13.0)
        private const val REV2_RT60_SEC = 1.08
        private const val REV2_HF_RATIO = 0.24

        // Post-reverb shaping (cleans low-mid buildup in the reverb tail)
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

        private const val PRE_DELAY_MS = 16.0
        private const val HALL_WET_BOOST = 2.65
        // Balanced -0.9 dB output trim + transparent soft-knee limiter prevents loudness spikes on high volume
        private val HALL_TRIM_GAIN = dbToLinear(-0.9)
        private const val SOFT_KNEE_THRESHOLD = 0.78
        private const val CEILING_LINEAR = 0.94

        private val REV1_DELAYS_MS = doubleArrayOf(31.19, 38.89, 46.03, 53.81, 61.73, 70.19, 78.77, 87.41)
        private val REV1_DIFF_MS = doubleArrayOf(4.19, 9.11, 15.23, 22.37)

        private val REV2_DELAYS_MS = doubleArrayOf(24.67, 32.51, 39.89, 47.59, 55.21, 62.99, 71.29, 79.63)
        private val REV2_DIFF_MS = doubleArrayOf(4.63, 10.31, 16.67, 23.81)

        private fun bandsForPreset(preset: EqualizerPreset): Array<EqBandSpec> = when (preset) {
            EqualizerPreset.FLAT -> emptyArray()
            EqualizerPreset.BASS_BOOST -> arrayOf(
                EqBandSpec(64.0, 1.1, 4.5),
                EqBandSpec(128.0, 1.0, 2.5),
                EqBandSpec(12000.0, 1.2, 1.5)
            )
            EqualizerPreset.VOCAL_CLARITY -> arrayOf(
                EqBandSpec(200.0, 1.1, -2.5),
                EqBandSpec(2500.0, 1.2, 3.5),
                EqBandSpec(5000.0, 1.0, 2.0)
            )
            EqualizerPreset.TREBLE_AIR -> arrayOf(
                EqBandSpec(4000.0, 1.0, 2.0),
                EqBandSpec(10000.0, 1.2, 3.8),
                EqBandSpec(16000.0, 1.4, 2.5)
            )
            EqualizerPreset.V_SHAPE -> arrayOf(
                EqBandSpec(64.0, 1.1, 4.0),
                EqBandSpec(1000.0, 1.2, -2.5),
                EqBandSpec(10000.0, 1.2, 3.5)
            )
            EqualizerPreset.WARM_LOUNGE -> arrayOf(
                EqBandSpec(80.0, 1.1, 2.5),
                EqBandSpec(6000.0, 1.2, -2.0),
                EqBandSpec(12000.0, 1.4, -3.0)
            )
            EqualizerPreset.ACOUSTIC_STUDIO -> arrayOf(
                EqBandSpec(80.0, 1.0, 2.0),
                EqBandSpec(400.0, 1.0, -1.5),
                EqBandSpec(3000.0, 1.2, 2.2),
                EqBandSpec(10000.0, 1.2, 2.0)
            )
        }

        private fun headroomTrimForPreset(preset: EqualizerPreset): Double = when (preset) {
            EqualizerPreset.FLAT -> 1.0
            EqualizerPreset.BASS_BOOST -> dbToLinear(-3.0)
            EqualizerPreset.VOCAL_CLARITY -> dbToLinear(-2.0)
            EqualizerPreset.TREBLE_AIR -> dbToLinear(-2.5)
            EqualizerPreset.V_SHAPE -> dbToLinear(-2.8)
            EqualizerPreset.WARM_LOUNGE -> dbToLinear(-1.5)
            EqualizerPreset.ACOUSTIC_STUDIO -> dbToLinear(-1.5)
        }

        private fun dbToLinear(db: Double): Double = 10.0.pow(db / 20.0)
    }

    private var currentSampleRate = 0
    private var wetMix = 0.0
    private var wetSmoothCoeff = 0.002
    private var limiterGain = 1.0

    private var preEqFull: Array<StereoBiquad> = emptyArray()
    private var preEqNoSub: Array<StereoBiquad> = emptyArray()
    private var postEq: Array<StereoBiquad> = emptyArray()

    private var reverb1: ConcertHallReverb? = null
    private var reverb2: ConcertHallReverb? = null

    // 100 Hz Linkwitz-Riley 2nd-order crossover (LP_Q0.5 - HP_Q0.5 sums flat allpass!)
    private var configuredSubCutoffHz = 100
    private var subLp: StereoBiquad? = null
    private var subHp: StereoBiquad? = null

    private var preDelayL = DoubleArray(1)
    private var preDelayR = DoubleArray(1)
    private var preDelayIdx = 0

    // Wet return smooth lowpass (~9 kHz) for silky non-harsh tail
    private var wetDampCoeff = 0.35
    private var wetDampStateL = 0.0
    private var wetDampStateR = 0.0

    private var configuredEqPreset = EqualizerPreset.FLAT
    private var eqBands: Array<StereoBiquad> = emptyArray()
    private var eqHeadroomGain = 1.0

    private var configuredHpfHz = 0
    private var hpfFilter: StereoBiquad? = null

    private var configuredLpfHz = 0
    private var lpfFilter: StereoBiquad? = null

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
        val hallActive = ConcertHallDspController.concertHallActive
        val eqPreset = ConcertHallDspController.equalizerPreset
        val hpfHz = ConcertHallDspController.highPassCutoffHz
        val lpfHz = ConcertHallDspController.lowPassCutoffHz
        val keepSubClean = ConcertHallDspController.preserveSubwoofer
        val subHz = ConcertHallDspController.subCutoffHz

        val hasExtraDsp = eqPreset != EqualizerPreset.FLAT || hpfHz > 0 || lpfHz > 0
        val targetWet = if (hallActive) ConcertHallDspController.intensity.toDouble().coerceIn(0.0, 1.0) else 0.0

        if (!hallActive && wetMix <= 1e-6 && !hasExtraDsp) {
            return
        }

        if (sr != currentSampleRate) {
            initForSampleRate(sr, eqPreset, hpfHz, lpfHz, subHz)
        } else {
            syncDynamicFilters(sr, eqPreset, hpfHz, lpfHz, subHz)
        }

        val rev1 = reverb1 ?: return
        val rev2 = reverb2 ?: return
        val preBands = if (keepSubClean) preEqNoSub else preEqFull
        val postBands = postEq
        val eqList = eqBands
        val trimEq = eqHeadroomGain
        val hpf = hpfFilter
        val lpf = lpfFilter
        val subLow = subLp
        val subHigh = subHp

        val releaseCoeff = 1.0 - exp(-1.0 / (0.060 * sr))
        val attackCoeff = 1.0 - exp(-1.0 / (0.003 * sr))

        var pos = offset
        for (i in 0 until frameCount) {
            if (hallActive || wetMix > 1e-6) {
                wetMix += (targetWet - wetMix) * wetSmoothCoeff
                if (!hallActive && wetMix <= 1e-6) {
                    wetMix = 0.0
                    resetReverbStates()
                    if (!hasExtraDsp) {
                        return
                    }
                }
            }

            var sigL = ((data[pos].toInt() and 0xFF) or (data[pos + 1].toInt() shl 8)).toDouble() / FULL_SCALE
            var sigR = if (ch == 2) {
                ((data[pos + 2].toInt() and 0xFF) or (data[pos + 3].toInt() shl 8)).toDouble() / FULL_SCALE
            } else {
                sigL
            }

            // 1. Optional Frequency Cutoffs (High-Pass & Low-Pass)
            if (hpf != null) {
                sigL = hpf.processLeft(sigL)
                sigR = hpf.processRight(sigR)
            }
            if (lpf != null) {
                sigL = lpf.processLeft(sigL)
                sigR = lpf.processRight(sigR)
            }

            // 2. Optional Multi-Band Equalizer Preset
            if (eqList.isNotEmpty()) {
                for (b in eqList.indices) {
                    sigL = eqList[b].processLeft(sigL)
                    sigR = eqList[b].processRight(sigR)
                }
                sigL *= trimEq
                sigR *= trimEq
            }

            // 3. Concert Hall Effect (either full-range or subwoofer-bypassed >= 100 Hz)
            var outSampleL = sigL
            var outSampleR = sigR
            if (hallActive || wetMix > 1e-6) {
                val subL: Double
                val subR: Double
                val upperL: Double
                val upperR: Double
                if (keepSubClean && subLow != null && subHigh != null) {
                    subL = subLow.processLeft(sigL)
                    subR = subLow.processRight(sigR)
                    // LR2 complementary sum: LP - HP yields flat allpass sum
                    upperL = -subHigh.processLeft(sigL)
                    upperR = -subHigh.processRight(sigR)
                } else {
                    subL = 0.0
                    subR = 0.0
                    upperL = sigL
                    upperR = sigR
                }

                var pL = upperL
                var pR = upperR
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

                rev2.process(tankInL + wet1L * 0.62, tankInR + wet1R * 0.62)
                val wet2L = rev2.outL * REV2_MIX_GAIN
                val wet2R = rev2.outR * REV2_MIX_GAIN

                var revTailL = (wet1L + wet2L) * HALL_WET_BOOST
                var revTailR = (wet1R + wet2R) * HALL_WET_BOOST
                for (b in postBands.indices) {
                    revTailL = postBands[b].processLeft(revTailL)
                    revTailR = postBands[b].processRight(revTailR)
                }

                // Smooth 1-pole dampening on wet tail to eliminate metallic sheen
                wetDampStateL += (revTailL - wetDampStateL) * wetDampCoeff
                wetDampStateR += (revTailR - wetDampStateR) * wetDampCoeff

                val hallScale = wetMix.pow(0.85) * 1.12
                val dryAtten = 1.0 - 0.18 * wetMix
                val hallUpperL = (pL * dryAtten + wetDampStateL * hallScale) * HALL_TRIM_GAIN
                val hallUpperR = (pR * dryAtten + wetDampStateR * hallScale) * HALL_TRIM_GAIN

                val wetFullL = if (keepSubClean) subL + hallUpperL else hallUpperL
                val wetFullR = if (keepSubClean) subR + hallUpperR else hallUpperR

                val blend = (wetMix / 0.15).coerceIn(0.0, 1.0)
                outSampleL = sigL + blend * (wetFullL - sigL)
                outSampleR = sigR + blend * (wetFullR - sigR)
            }

            // 4. Transparent soft-knee + envelope peak limiter (zero harsh clipping at max volume)
            val shapedL = softKneeLimit(outSampleL)
            val shapedR = softKneeLimit(outSampleR)
            val peak = max(abs(shapedL), abs(shapedR))
            val targetGain = if (peak > CEILING_LINEAR) CEILING_LINEAR / peak else 1.0
            limiterGain += if (targetGain < limiterGain) {
                (targetGain - limiterGain) * attackCoeff
            } else {
                (targetGain - limiterGain) * releaseCoeff
            }

            val finalL = (shapedL * limiterGain * FULL_SCALE).roundToInt().coerceIn(MIN_PCM, MAX_PCM)
            data[pos] = (finalL and 0xFF).toByte()
            data[pos + 1] = ((finalL ushr 8) and 0xFF).toByte()

            if (ch == 2) {
                val finalR = (shapedR * limiterGain * FULL_SCALE).roundToInt().coerceIn(MIN_PCM, MAX_PCM)
                data[pos + 2] = (finalR and 0xFF).toByte()
                data[pos + 3] = ((finalR ushr 8) and 0xFF).toByte()
            }

            pos += bytesPerFrame
        }
    }

    private fun softKneeLimit(x: Double): Double {
        return when {
            x > SOFT_KNEE_THRESHOLD -> {
                val span = 1.0 - SOFT_KNEE_THRESHOLD
                SOFT_KNEE_THRESHOLD + span * tanh((x - SOFT_KNEE_THRESHOLD) / span)
            }
            x < -SOFT_KNEE_THRESHOLD -> {
                val span = 1.0 - SOFT_KNEE_THRESHOLD
                -SOFT_KNEE_THRESHOLD - span * tanh((-x - SOFT_KNEE_THRESHOLD) / span)
            }
            else -> x
        }
    }

    private fun initForSampleRate(
        sampleRate: Int,
        eqPreset: EqualizerPreset,
        hpfHz: Int,
        lpfHz: Int,
        subHz: Int
    ) {
        currentSampleRate = sampleRate
        wetSmoothCoeff = 1.0 - exp(-1.0 / (0.020 * sampleRate))
        wetDampCoeff = (1.0 - exp(-2.0 * PI * 9500.0 / sampleRate)).coerceIn(0.05, 0.95)
        limiterGain = 1.0
        wetDampStateL = 0.0
        wetDampStateR = 0.0

        preEqFull = Array(PRE_EQ_BANDS_FULL.size) { idx ->
            val s = PRE_EQ_BANDS_FULL[idx]
            StereoBiquad.peaking(sampleRate, s.freqHz, s.bwOctaves, s.gainDb)
        }
        preEqNoSub = Array(PRE_EQ_BANDS_NO_SUB.size) { idx ->
            val s = PRE_EQ_BANDS_NO_SUB[idx]
            StereoBiquad.peaking(sampleRate, s.freqHz, s.bwOctaves, s.gainDb)
        }
        postEq = Array(POST_EQ_BANDS.size) { idx ->
            val s = POST_EQ_BANDS[idx]
            StereoBiquad.peaking(sampleRate, s.freqHz, s.bwOctaves, s.gainDb)
        }

        rebuildSubCrossover(sampleRate, subHz)

        reverb1 = ConcertHallReverb(sampleRate, REV1_DELAYS_MS, REV1_DIFF_MS, REV1_RT60_SEC, REV1_HF_RATIO)
        reverb2 = ConcertHallReverb(sampleRate, REV2_DELAYS_MS, REV2_DIFF_MS, REV2_RT60_SEC, REV2_HF_RATIO)

        val preDelaySamples = (sampleRate * PRE_DELAY_MS / 1000.0).roundToInt().coerceAtLeast(1)
        preDelayL = DoubleArray(preDelaySamples)
        preDelayR = DoubleArray(preDelaySamples)
        preDelayIdx = 0

        rebuildEqualizer(sampleRate, eqPreset)
        rebuildHpf(sampleRate, hpfHz)
        rebuildLpf(sampleRate, lpfHz)
    }

    private fun syncDynamicFilters(
        sampleRate: Int,
        eqPreset: EqualizerPreset,
        hpfHz: Int,
        lpfHz: Int,
        subHz: Int
    ) {
        if (eqPreset != configuredEqPreset) {
            rebuildEqualizer(sampleRate, eqPreset)
        }
        if (hpfHz != configuredHpfHz) {
            rebuildHpf(sampleRate, hpfHz)
        }
        if (lpfHz != configuredLpfHz) {
            rebuildLpf(sampleRate, lpfHz)
        }
        if (subHz != configuredSubCutoffHz) {
            rebuildSubCrossover(sampleRate, subHz)
        }
    }

    private fun rebuildSubCrossover(sampleRate: Int, hz: Int) {
        val clamped = hz.coerceIn(10, 120)
        configuredSubCutoffHz = clamped
        subLp = StereoBiquad.lowPass(sampleRate, clamped.toDouble(), q = 0.5)
        subHp = StereoBiquad.highPass(sampleRate, clamped.toDouble(), q = 0.5)
    }

    private fun rebuildEqualizer(sampleRate: Int, preset: EqualizerPreset) {
        configuredEqPreset = preset
        val specs = bandsForPreset(preset)
        eqBands = Array(specs.size) { i ->
            val s = specs[i]
            StereoBiquad.peaking(sampleRate, s.freqHz, s.bwOctaves, s.gainDb)
        }
        eqHeadroomGain = headroomTrimForPreset(preset)
    }

    private fun rebuildHpf(sampleRate: Int, hz: Int) {
        configuredHpfHz = hz
        hpfFilter = if (hz > 0) {
            StereoBiquad.highPass(sampleRate, hz.toDouble(), q = 0.70710678)
        } else {
            null
        }
    }

    private fun rebuildLpf(sampleRate: Int, hz: Int) {
        configuredLpfHz = hz
        lpfFilter = if (hz > 0) {
            StereoBiquad.lowPass(sampleRate, hz.toDouble(), q = 0.70710678)
        } else {
            null
        }
    }

    private fun resetReverbStates() {
        for (b in preEqFull) b.reset()
        for (b in preEqNoSub) b.reset()
        for (b in postEq) b.reset()
        subLp?.reset()
        subHp?.reset()
        reverb1?.reset()
        reverb2?.reset()
        preDelayL.fill(0.0)
        preDelayR.fill(0.0)
        preDelayIdx = 0
        wetDampStateL = 0.0
        wetDampStateR = 0.0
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

            fun lowPass(sampleRate: Int, cutoffHz: Double, q: Double = 1.0 / sqrt(2.0)): StereoBiquad {
                val f = cutoffHz.coerceIn(10.0, sampleRate * 0.45)
                val w0 = 2.0 * PI * f / sampleRate
                val cosW0 = cos(w0)
                val alpha = sin(w0) / (2.0 * q)
                val a0 = 1.0 + alpha
                val b1 = (1.0 - cosW0) / a0
                return StereoBiquad(
                    b0 = b1 * 0.5,
                    b1 = b1,
                    b2 = b1 * 0.5,
                    a1 = (-2.0 * cosW0) / a0,
                    a2 = (1.0 - alpha) / a0
                )
            }

            fun highPass(sampleRate: Int, cutoffHz: Double, q: Double = 1.0 / sqrt(2.0)): StereoBiquad {
                val f = cutoffHz.coerceIn(10.0, sampleRate * 0.45)
                val w0 = 2.0 * PI * f / sampleRate
                val cosW0 = cos(w0)
                val alpha = sin(w0) / (2.0 * q)
                val a0 = 1.0 + alpha
                val b0 = (1.0 + cosW0) * 0.5 / a0
                return StereoBiquad(
                    b0 = b0,
                    b1 = -(1.0 + cosW0) / a0,
                    b2 = b0,
                    a1 = (-2.0 * cosW0) / a0,
                    a2 = (1.0 - alpha) / a0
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
            AllpassDiffuser((sampleRate * diffMs[i] / 1000.0).roundToInt().coerceAtLeast(4), 0.65)
        }
        private val diffR = Array(diffMs.size) { i ->
            AllpassDiffuser((sampleRate * (diffMs[i] + 0.53) / 1000.0).roundToInt().coerceAtLeast(4), 0.65)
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

            outL = (taps[0] + taps[2] - taps[4] - taps[6]) * 0.65
            outR = (taps[1] - taps[3] + taps[5] - taps[7]) * 0.65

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
                val inj = if (i % 2 == 0) sL * 0.40 else sR * 0.40
                val buf = buffers[i]
                val p = idx[i]
                buf[p] = (inj + h[i]).coerceIn(-1.25, 1.25)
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
