package com.opendrive

import com.opendrive.androidauto.AndroidAutoHotspotMode
import com.opendrive.androidauto.AndroidAutoTransportMode
import com.opendrive.carplay.CarPlayHotspotMode
import com.opendrive.carplay.CarPlayTransportMode
import com.opendrive.session.OpenDriveSettings
import org.junit.Assert.assertEquals
import org.junit.Test

class OpenDriveSettingsHotspotTest {

    @Test
    fun hotspotModesAndManualCredentialsMapToBothAdapters() {
        val settings = OpenDriveSettings(
            carPlayTransport = CarPlayTransportMode.WIRELESS,
            carPlayHotspotMode = CarPlayHotspotMode.MANUAL,
            carPlayManualSsid = "CarPlayAP",
            carPlayManualPassphrase = "password123",
            aaTransport = AndroidAutoTransportMode.WIRELESS_NATIVE,
            aaHotspotMode = AndroidAutoHotspotMode.MANUAL,
            aaManualSsid = "AndroidAutoAP",
            aaManualPassphrase = "aapassword1",
            aaServerIp = "192.168.43.1",
            aaServerPort = 5288
        )

        val cpConfig = settings.toCarPlayConfig()
        assertEquals(CarPlayHotspotMode.MANUAL, cpConfig.hotspotMode)
        assertEquals("CarPlayAP", cpConfig.manualHotspotSsid)
        assertEquals("password123", cpConfig.manualHotspotPassphrase)

        val aaConfig = settings.toAndroidAutoConfig()
        assertEquals(AndroidAutoHotspotMode.MANUAL, aaConfig.hotspotMode)
        assertEquals("AndroidAutoAP", aaConfig.manualHotspotSsid)
        assertEquals("aapassword1", aaConfig.manualHotspotPassphrase)
        assertEquals("192.168.43.1", aaConfig.targetIp)
        assertEquals(5288, aaConfig.targetPort)
    }

    @Test
    fun saveAndReconnectSwitchesTransportWhenUserExplicitlyChangesIt() {
        val previous = OpenDriveSettings(
            carPlayTransport = CarPlayTransportMode.WIRED,
            aaTransport = AndroidAutoTransportMode.WIRED_USB
        )
        val updated = previous.copy(
            carPlayTransport = CarPlayTransportMode.WIRELESS,
            aaTransport = AndroidAutoTransportMode.WIRELESS_NATIVE
        )

        assertEquals(
            CarPlayTransportMode.WIRELESS,
            updated.resolveReconnectCarPlayTransport(previous, CarPlayTransportMode.WIRED)
        )
        assertEquals(
            AndroidAutoTransportMode.WIRELESS_NATIVE,
            updated.resolveReconnectAndroidAutoTransport(previous, AndroidAutoTransportMode.WIRED_USB)
        )
    }
}
