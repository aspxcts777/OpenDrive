package com.opendrive

import com.opendrive.audio.ConcertHallDspController
import com.opendrive.audio.EqualizerPreset
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConcertHallDspTest {

    @After
    fun resetController() {
        ConcertHallDspController.setMicActive(false)
        ConcertHallDspController.configureAll(
            enabled = false,
            intensity = 0.55f,
            preserveSubwoofer = true,
            subCutoffHz = 100,
            equalizerPreset = EqualizerPreset.FLAT,
            highPassCutoffHz = 0,
            lowPassCutoffHz = 0
        )
    }

    @Test
    fun disabledControllerPassesPcmThroughUnchanged() {
        ConcertHallDspController.configure(enabled = false, intensity = 1.0f)
        val filter = ConcertHallDspController.createMediaPcmFilter()

        val pcm = byteArrayOf(0x10, 0x20, 0x30, 0x40, 0x00, 0x10, 0xFF.toByte(), 0x7F)
        val expected = pcm.copyOf()

        filter(pcm, 0, pcm.size, 48_000, 2)

        assertFalse(ConcertHallDspController.enabled)
        assertArrayEquals(expected, pcm)
    }

    @Test
    fun zeroIntensityPassesPcmThroughUnchangedEvenWhenEnabled() {
        ConcertHallDspController.configure(enabled = true, intensity = 0.0f)
        val filter = ConcertHallDspController.createMediaPcmFilter()

        val pcm = generateToneBurstPcm(sampleRate = 48_000, channels = 2, burstMs = 40, totalMs = 120)
        val expected = pcm.copyOf()

        filter(pcm, 0, pcm.size, 48_000, 2)

        assertArrayEquals(expected, pcm)
    }

    @Test
    fun micActiveBypassesReverbWithoutLosingConfigAndRestoresOnRelease() {
        ConcertHallDspController.configure(enabled = true, intensity = 0.85f)
        val filter = ConcertHallDspController.createMediaPcmFilter()
        val sampleRate = 48_000
        val channels = 2

        // Warm up wetMix while mic is inactive
        val warmPcm = generateToneBurstPcm(sampleRate, channels, burstMs = 100, totalMs = 200, amplitude = 12_000.0)
        filter(warmPcm, 0, warmPcm.size, sampleRate, channels)

        // Activate mic/call state: reverb should ramp down while saved config stays intact
        ConcertHallDspController.setMicActive(true)
        assertTrue(ConcertHallDspController.micActive)
        assertTrue(ConcertHallDspController.enabled)
        assertEquals(0.85f, ConcertHallDspController.intensity, 0.0001f)
        assertFalse(ConcertHallDspController.effectivelyActive)

        val micTailPcm = generateToneBurstPcm(sampleRate, channels, burstMs = 60, totalMs = 900, amplitude = 12_000.0)
        filter(micTailPcm, 0, micTailPcm.size, sampleRate, channels)
        val tailWhileMicActive = computeRmsInRange(micTailPcm, sampleRate, channels, startMs = 300, endMs = 850)
        assertTrue("Expected minimal/no reverb tail while mic is active, got $tailWhileMicActive", tailWhileMicActive < 40.0)

        // Release mic/call state: reverb should return automatically
        ConcertHallDspController.setMicActive(false)
        assertFalse(ConcertHallDspController.micActive)
        assertTrue(ConcertHallDspController.effectivelyActive)

        val restoredPcm = generateToneBurstPcm(sampleRate, channels, burstMs = 150, totalMs = 1200, amplitude = 14_000.0)
        filter(restoredPcm, 0, restoredPcm.size, sampleRate, channels)
        val restoredTailRms = computeRmsInRange(restoredPcm, sampleRate, channels, startMs = 350, endMs = 950)
        assertTrue("Expected reverb tail to return after mic inactive, got $restoredTailRms", restoredTailRms > 90.0)
    }

    @Test
    fun enabledControllerGeneratesConcertHallTailAndClampsConfig() {
        ConcertHallDspController.configure(enabled = true, intensity = 2.5f)
        assertTrue(ConcertHallDspController.enabled)
        assertEquals(1.0f, ConcertHallDspController.intensity, 0.0001f)

        val filter = ConcertHallDspController.createMediaPcmFilter()
        val sampleRate = 48_000
        val channels = 2
        val totalMs = 2000
        val pcm = generateToneBurstPcm(
            sampleRate = sampleRate,
            channels = channels,
            burstMs = 150,
            totalMs = totalMs,
            amplitude = 14_000.0
        )

        filter(pcm, 0, pcm.size, sampleRate, channels)

        val earlyToMidTailRms = computeRmsInRange(pcm, sampleRate, channels, startMs = 400, endMs = 1000)
        val laterTailRms = computeRmsInRange(pcm, sampleRate, channels, startMs = 1050, endMs = 1650)
        val leftRightDiff = computeStereoDifferenceRms(pcm, sampleRate, channels, startMs = 300, endMs = 1100)

        assertTrue(
            "Expected audible concert hall reverb tail around 400-1000ms, got $earlyToMidTailRms",
            earlyToMidTailRms > 90.0
        )
        assertTrue(
            "Expected hall tail to decay over time ($laterTailRms < $earlyToMidTailRms)",
            laterTailRms < earlyToMidTailRms
        )
        assertTrue(
            "Expected stereo decorrelation across L/R channels, got diff=$leftRightDiff",
            leftRightDiff > 25.0
        )
    }

    @Test
    fun intensityScalesReverbTailSmoothlyAcrossSampleRatesAndMono() {
        val sampleRate = 44_100

        ConcertHallDspController.configure(enabled = true, intensity = 0.25f)
        val lowFilter = ConcertHallDspController.createMediaPcmFilter()
        val lowPcm = generateToneBurstPcm(sampleRate, channels = 1, burstMs = 120, totalMs = 1000, amplitude = 12_000.0)
        lowFilter(lowPcm, 0, lowPcm.size, sampleRate, 1)

        ConcertHallDspController.configure(enabled = true, intensity = 1.0f)
        val highFilter = ConcertHallDspController.createMediaPcmFilter()
        val highPcm = generateToneBurstPcm(sampleRate, channels = 1, burstMs = 120, totalMs = 1000, amplitude = 12_000.0)
        highFilter(highPcm, 0, highPcm.size, sampleRate, 1)

        val lowTailRms = computeRmsInRange(lowPcm, sampleRate, channels = 1, startMs = 350, endMs = 950)
        val highTailRms = computeRmsInRange(highPcm, sampleRate, channels = 1, startMs = 350, endMs = 950)

        assertTrue("Expected 25% intensity tail > 15, got $lowTailRms", lowTailRms > 15.0)
        assertTrue(
            "Expected 100% intensity tail ($highTailRms) noticeably louder than 25% tail ($lowTailRms)",
            highTailRms > lowTailRms * 1.4
        )
    }

    @Test
    fun preserveSubwooferKeepsLowBassCleanWithoutSubwooferReverbMud() {
        val sampleRate = 48_000
        ConcertHallDspController.configureAll(
            enabled = true,
            intensity = 1.0f,
            preserveSubwoofer = true,
            equalizerPreset = EqualizerPreset.FLAT,
            highPassCutoffHz = 0,
            lowPassCutoffHz = 0
        )
        val filter = ConcertHallDspController.createMediaPcmFilter()
        val subPcm = generateSingleSineBurstPcm(sampleRate, freqHz = 45.0, burstMs = 200, totalMs = 1000, amplitude = 16_000.0)
        filter(subPcm, 0, subPcm.size, sampleRate, 2)

        // Sub-bass tail well after burst ends should stay very quiet when sub is bypassed from reverb
        val subTailRms = computeRmsInRange(subPcm, sampleRate, channels = 2, startMs = 450, endMs = 950)
        assertTrue("Expected minimal sub-bass reverb tail when preserveSubwoofer=true, got $subTailRms", subTailRms < 350.0)
    }

    @Test
    fun equalizerAndFrequencyCutoffsShapeSpectrumWithoutClippingHighVolume() {
        val sampleRate = 48_000
        ConcertHallDspController.configureAll(
            enabled = true,
            intensity = 0.85f,
            preserveSubwoofer = true,
            equalizerPreset = EqualizerPreset.V_SHAPE,
            highPassCutoffHz = 120,
            lowPassCutoffHz = 8000
        )
        val filter = ConcertHallDspController.createMediaPcmFilter()

        // High-amplitude 50 Hz rumble should be attenuated cleanly by 120 Hz HPF without clipping
        val lowPcm = generateSingleSineBurstPcm(sampleRate, freqHz = 40.0, burstMs = 300, totalMs = 300, amplitude = 28_000.0)
        filter(lowPcm, 0, lowPcm.size, sampleRate, 2)
        val attenuatedLowRms = computeRmsInRange(lowPcm, sampleRate, channels = 2, startMs = 100, endMs = 290)
        assertTrue("Expected 120 Hz HPF to attenuate 40 Hz (< 5000 RMS), got $attenuatedLowRms", attenuatedLowRms < 5000.0)
    }

    @Test
    fun subFrequencyClampsAndRunsDownTo10HzAndUpTo120Hz() {
        val sampleRate = 48_000

        ConcertHallDspController.configureAll(
            enabled = true,
            intensity = 0.8f,
            preserveSubwoofer = true,
            subCutoffHz = 2,
            highPassCutoffHz = 10
        )
        assertEquals(10, ConcertHallDspController.subCutoffHz)
        val filterLow = ConcertHallDspController.createMediaPcmFilter()
        val pcmLow = generateSingleSineBurstPcm(sampleRate, freqHz = 35.0, burstMs = 150, totalMs = 300, amplitude = 15_000.0)
        filterLow(pcmLow, 0, pcmLow.size, sampleRate, 2)
        val rmsLow = computeRmsInRange(pcmLow, sampleRate, channels = 2, startMs = 20, endMs = 140)
        assertTrue("Expected clean audio around 35 Hz with 10 Hz subsonic HPF, got $rmsLow", rmsLow > 7_000.0)

        ConcertHallDspController.configureAll(
            enabled = true,
            intensity = 0.8f,
            preserveSubwoofer = true,
            subCutoffHz = 200,
            highPassCutoffHz = 0
        )
        assertEquals(120, ConcertHallDspController.subCutoffHz)
        val filterHigh = ConcertHallDspController.createMediaPcmFilter()
        val pcmHigh = generateSingleSineBurstPcm(sampleRate, freqHz = 50.0, burstMs = 200, totalMs = 900, amplitude = 15_000.0)
        filterHigh(pcmHigh, 0, pcmHigh.size, sampleRate, 2)
        val tailHighSub = computeRmsInRange(pcmHigh, sampleRate, channels = 2, startMs = 450, endMs = 850)
        assertTrue("Expected quiet sub tail at 120 Hz crossover, got $tailHighSub", tailHighSub < 400.0)
    }

    private fun generateSingleSineBurstPcm(
        sampleRate: Int,
        freqHz: Double,
        burstMs: Int,
        totalMs: Int,
        amplitude: Double
    ): ByteArray {
        val totalFrames = (sampleRate * totalMs) / 1000
        val burstFrames = (sampleRate * burstMs) / 1000
        val pcm = ByteArray(totalFrames * 4)
        for (frame in 0 until burstFrames) {
            val t = frame.toDouble() / sampleRate
            val sample = (sin(2.0 * Math.PI * freqHz * t) * amplitude).toInt().coerceIn(-32768, 32767)
            val base = frame * 4
            pcm[base] = (sample and 0xFF).toByte()
            pcm[base + 1] = ((sample ushr 8) and 0xFF).toByte()
            pcm[base + 2] = (sample and 0xFF).toByte()
            pcm[base + 3] = ((sample ushr 8) and 0xFF).toByte()
        }
        return pcm
    }

    private fun generateToneBurstPcm(
        sampleRate: Int,
        channels: Int,
        burstMs: Int,
        totalMs: Int,
        amplitude: Double = 10_000.0
    ): ByteArray {
        val totalFrames = (sampleRate * totalMs) / 1000
        val burstFrames = (sampleRate * burstMs) / 1000
        val bytesPerFrame = channels * 2
        val pcm = ByteArray(totalFrames * bytesPerFrame)

        for (frame in 0 until burstFrames) {
            val t = frame.toDouble() / sampleRate
            val sampleFloat = (0.55 * sin(2.0 * Math.PI * 440.0 * t) +
                0.30 * sin(2.0 * Math.PI * 2500.0 * t) +
                0.15 * sin(2.0 * Math.PI * 6000.0 * t))
            val sample = (sampleFloat * amplitude).toInt().coerceIn(-32768, 32767)
            val base = frame * bytesPerFrame
            pcm[base] = (sample and 0xFF).toByte()
            pcm[base + 1] = ((sample ushr 8) and 0xFF).toByte()
            if (channels == 2) {
                pcm[base + 2] = (sample and 0xFF).toByte()
                pcm[base + 3] = ((sample ushr 8) and 0xFF).toByte()
            }
        }
        return pcm
    }

    private fun computeRmsInRange(
        pcm: ByteArray,
        sampleRate: Int,
        channels: Int,
        startMs: Int,
        endMs: Int
    ): Double {
        val startFrame = (sampleRate * startMs) / 1000
        val endFrame = (sampleRate * endMs) / 1000
        val bytesPerFrame = channels * 2
        var sumSq = 0.0
        var count = 0
        for (frame in startFrame until endFrame) {
            for (ch in 0 until channels) {
                val idx = frame * bytesPerFrame + ch * 2
                val sample = ((pcm[idx].toInt() and 0xFF) or (pcm[idx + 1].toInt() shl 8)).toShort().toDouble()
                sumSq += sample * sample
                count++
            }
        }
        return if (count == 0) 0.0 else sqrt(sumSq / count)
    }

    private fun computeStereoDifferenceRms(
        pcm: ByteArray,
        sampleRate: Int,
        channels: Int,
        startMs: Int,
        endMs: Int
    ): Double {
        if (channels < 2) return 0.0
        val startFrame = (sampleRate * startMs) / 1000
        val endFrame = (sampleRate * endMs) / 1000
        val bytesPerFrame = channels * 2
        var sumSq = 0.0
        var count = 0
        for (frame in startFrame until endFrame) {
            val idx = frame * bytesPerFrame
            val left = ((pcm[idx].toInt() and 0xFF) or (pcm[idx + 1].toInt() shl 8)).toShort().toDouble()
            val right = ((pcm[idx + 2].toInt() and 0xFF) or (pcm[idx + 3].toInt() shl 8)).toShort().toDouble()
            val diff = abs(left - right)
            sumSq += diff * diff
            count++
        }
        return if (count == 0) 0.0 else sqrt(sumSq / count)
    }
}