package com.opendrive.androidauto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class AndroidAutoAdapterConfigTest {
    @Test
    fun defaultConfigHasExpectedDefaults() {
        val cfg = AndroidAutoAdapterConfig()
        assertEquals(AndroidAutoTransportMode.WIRED_USB, cfg.transport)
        assertEquals(AndroidAutoResolution.RES_1280x720, cfg.resolution)
        assertEquals(60, cfg.fps)
        assertEquals(AndroidAutoVideoCodec.H264, cfg.codec)
        assertEquals(5277, cfg.targetPort)
    }

    @Test
    fun initialStateIsIdle() {
        val state = AndroidAutoAdapterState()
        assertFalse(state.running)
        assertFalse(state.streaming)
        assertEquals(AndroidAutoCoreStage.IDLE, state.stageCode)
    }
}
