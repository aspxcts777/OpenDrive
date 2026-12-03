package com.opendrive.carplay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CarPlayAdapterConfigTest {
    @Test
    fun defaultConfigHasValidDefaults() {
        val cfg = CarPlayAdapterConfig()
        assertEquals(CarPlayTransportMode.WIRED, cfg.transport)
        assertEquals(CarPlayMfiMode.LOCAL_FILES, cfg.mfiMode)
        assertEquals(CarPlayResolutionPreset.NATIVE, cfg.resolutionPreset)
        assertEquals(10, cfg.displayScaleTenths)
        assertFalse(cfg.hasLocalPkcsCredentials())
        assertFalse(cfg.isAuthReady())
        assertEquals(1920, cfg.widthPixels)
        assertEquals(1080, cfg.heightPixels)
        assertEquals(60, cfg.fps)
        assertTrue(cfg.hevcEnabled)
    }

    @Test
    fun localPkcsCredentialsMarkConfigReady() {
        val cfg = CarPlayAdapterConfig(
            localMfiCertificateUri = "content://com.opendrive.fileprovider/carplay_internal/cert.p7b",
            localMfiPrivateKeyUri = "content://com.opendrive.fileprovider/carplay_internal/key.pk8"
        )
        assertTrue(cfg.hasLocalPkcsCredentials())
        assertTrue(cfg.isAuthReady())
    }

    @Test
    fun initialAdapterStateIsIdle() {
        val state = CarPlayAdapterState()
        assertFalse(state.running)
        assertFalse(state.streaming)
        assertEquals(CarPlayCoreStage.IDLE, state.stageCode)
    }
}
