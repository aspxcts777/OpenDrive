package com.opendrive.androidauto

import com.andrerinas.openheadunit.aap.protocol.proto.Control
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class AndroidAutoAdapterConfigTest {
    @Test
    fun defaultConfigHasExpectedDefaults() {
        val cfg = AndroidAutoAdapterConfig()
        assertEquals(AndroidAutoTransportMode.WIRED_USB, cfg.transport)
        assertEquals(AndroidAutoResolution.AUTO, cfg.resolution)
        assertEquals(60, cfg.fps)
        assertEquals(AndroidAutoVideoCodec.H264, cfg.codec)
        assertEquals(5277, cfg.targetPort)
    }

    @Test
    fun autoResolutionPicksBestContainerForHeadUnitScreen() {
        val fhd = AndroidAutoDisplayResolver.resolve(AndroidAutoResolution.AUTO, 1920, 1080)
        assertEquals(1920, fhd.width)
        assertEquals(1080, fhd.height)
        assertEquals(Control.Service.MediaSinkService.VideoConfiguration.VideoCodecResolutionType._1920x1080, fhd.codecResolution)

        val wide720 = AndroidAutoDisplayResolver.resolve(AndroidAutoResolution.AUTO, 1920, 720)
        assertEquals(1280, wide720.width)
        assertEquals(720, wide720.height)
        assertEquals(Control.Service.MediaSinkService.VideoConfiguration.VideoCodecResolutionType._1280x720, wide720.codecResolution)

        val headUnit1024 = AndroidAutoDisplayResolver.resolve(AndroidAutoResolution.AUTO, 1024, 600)
        assertEquals(1280, headUnit1024.width)
        assertEquals(720, headUnit1024.height)

        val small = AndroidAutoDisplayResolver.resolve(AndroidAutoResolution.AUTO, 800, 480)
        assertEquals(800, small.width)
        assertEquals(480, small.height)
        assertEquals(Control.Service.MediaSinkService.VideoConfiguration.VideoCodecResolutionType._800x480, small.codecResolution)

        val portrait = AndroidAutoDisplayResolver.resolve(AndroidAutoResolution.AUTO, 1080, 2400)
        assertEquals(1080, portrait.width)
        assertEquals(1920, portrait.height)
        assertEquals(Control.Service.MediaSinkService.VideoConfiguration.VideoCodecResolutionType._1080x1920, portrait.codecResolution)

        val manual = AndroidAutoDisplayResolver.resolve(AndroidAutoResolution.RES_800x480, 1920, 1080)
        assertEquals(800, manual.width)
        assertEquals(480, manual.height)
    }

    @Test
    fun initialStateIsIdle() {
        val state = AndroidAutoAdapterState()
        assertFalse(state.running)
        assertFalse(state.streaming)
        assertEquals(AndroidAutoCoreStage.IDLE, state.stageCode)
    }
}
