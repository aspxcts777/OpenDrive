package com.opendrive

import com.opendrive.androidauto.AndroidAutoResolution
import com.opendrive.androidauto.AndroidAutoTransportMode
import com.opendrive.carplay.CarPlayMfiMode
import com.opendrive.carplay.CarPlayResolutionPreset
import com.opendrive.carplay.CarPlayTransportMode
import com.opendrive.session.OpenDriveSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenDriveSettingsTest {
    @Test
    fun defaultCarPlaySettingsUseLocalPk8AndP7bWithoutHardware() {
        val defaults = OpenDriveSettings()
        assertFalse(defaults.hasCarPlayAuthConfigured())
        assertEquals(CarPlayResolutionPreset.NATIVE, defaults.carPlayResolutionPreset)
        assertEquals(AndroidAutoResolution.AUTO, defaults.aaResolution)
        assertEquals(10, defaults.carPlayScaleTenths)

        val configured = defaults.copy(
            carPlayLocalCertUri = "content://com.opendrive.fileprovider/carplay_internal/mfi.p7b",
            carPlayLocalKeyUri = "content://com.opendrive.fileprovider/carplay_internal/mfi.pk8",
            carPlayResolutionPreset = CarPlayResolutionPreset.RES_1920x1080,
            carPlayScaleTenths = 8
        )
        assertTrue(configured.hasCarPlayAuthConfigured())
        val cp = configured.toCarPlayConfig()
        assertEquals(CarPlayMfiMode.LOCAL_FILES, cp.mfiMode)
        assertEquals(CarPlayResolutionPreset.RES_1920x1080, cp.resolutionPreset)
        assertEquals(8, cp.displayScaleTenths)
        assertEquals("content://com.opendrive.fileprovider/carplay_internal/mfi.p7b", cp.localMfiCertificateUri)
        assertEquals("content://com.opendrive.fileprovider/carplay_internal/mfi.pk8", cp.localMfiPrivateKeyUri)
    }

    @Test
    fun settingsConvertToCarPlayAndAndroidAutoConfigs() {
        val settings = OpenDriveSettings(
            oemName = "Porsche",
            oemModel = "PCM",
            oemIconPath = "/data/user/0/com.opendrive/files/oem/oem_icon.png",
            carPlayTransport = CarPlayTransportMode.WIRELESS,
            carPlayLocalCertUri = "content://docs/cert.p7b",
            carPlayLocalKeyUri = "content://docs/key.pk8",
            aaTransport = AndroidAutoTransportMode.HEADUNIT_SERVER_TCP,
            aaServerIp = "192.168.1.99",
            aaResolution = AndroidAutoResolution.RES_1920x1080
        )

        val cp = settings.toCarPlayConfig()
        assertEquals(CarPlayTransportMode.WIRELESS, cp.transport)
        assertEquals(CarPlayMfiMode.LOCAL_FILES, cp.mfiMode)
        assertEquals("Porsche", cp.oemLabel)
        assertEquals("Porsche", cp.manufacturer)
        assertEquals("PCM", cp.model)
        assertEquals("/data/user/0/com.opendrive/files/oem/oem_icon.png", cp.oemIconPath)

        val aa = settings.toAndroidAutoConfig()
        assertEquals(AndroidAutoTransportMode.HEADUNIT_SERVER_TCP, aa.transport)
        assertEquals("192.168.1.99", aa.targetIp)
        assertEquals(1920, aa.resolution.width)
        assertEquals(1080, aa.resolution.height)
        assertEquals("Porsche", aa.vehicleMake)
        assertEquals("PCM", aa.headUnitModel)
        assertTrue(settings.autoConnectUsb)
    }

    @Test
    fun saveAndReconnectPreservesActiveWirelessModeUnlessTransportExplicitlyChanged() {
        val previous = OpenDriveSettings(
            carPlayTransport = CarPlayTransportMode.WIRED,
            aaTransport = AndroidAutoTransportMode.WIRED_USB
        )
        // User launched Wireless CarPlay / Wireless AA from Home, opened Settings, and only changed FPS/codec.
        val updatedOtherFields = previous.copy(carPlayFps = 30, aaNightMode = true)
        assertEquals(
            CarPlayTransportMode.WIRELESS,
            updatedOtherFields.resolveReconnectCarPlayTransport(previous, CarPlayTransportMode.WIRELESS)
        )
        assertEquals(
            AndroidAutoTransportMode.WIRELESS_NATIVE,
            updatedOtherFields.resolveReconnectAndroidAutoTransport(previous, AndroidAutoTransportMode.WIRELESS_NATIVE)
        )

        // User explicitly switched Default Transport inside Settings -> honor the new choice.
        val updatedTransport = previous.copy(carPlayTransport = CarPlayTransportMode.WIRED, carPlayFps = 30)
            .copy(carPlayTransport = CarPlayTransportMode.WIRELESS)
        assertEquals(
            CarPlayTransportMode.WIRELESS,
            updatedTransport.resolveReconnectCarPlayTransport(previous, CarPlayTransportMode.WIRED)
        )
    }
}
