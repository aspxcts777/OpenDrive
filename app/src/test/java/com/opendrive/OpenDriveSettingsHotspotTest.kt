package com.opendrive

import com.opendrive.androidauto.AndroidAutoAdapterState
import com.opendrive.androidauto.AndroidAutoHotspotMode
import com.opendrive.androidauto.AndroidAutoTransportMode
import com.opendrive.androidauto.AndroidAutoWirelessManager
import com.opendrive.carplay.CarPlayAdapterState
import com.opendrive.carplay.CarPlayHotspotMode
import com.opendrive.carplay.CarPlayTransportMode
import com.opendrive.session.OpenDriveSettings
import com.opendrive.session.OpenDriveUiState
import com.opendrive.wireless.HeadunitHotspotController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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

    @Test
    fun wirelessFallbackMessagesAndInitialStatesAreAlignedForCarPlayAndAa() {
        val expectedFallback =
            "Looks like something went wrong or this headunit doesn't support Wi-Fi Direct. Connect via local hotspot"
        assertEquals(expectedFallback, HeadunitHotspotController.WIFI_DIRECT_FALLBACK_MESSAGE)
        assertEquals(expectedFallback, AndroidAutoWirelessManager.WIFI_DIRECT_FALLBACK_MESSAGE)
        assertEquals("Taking time? Connect to Wi-Fi manually", HeadunitHotspotController.TAKING_TIME_HINT)

        val ui = OpenDriveUiState()
        assertFalse(ui.wirelessTakingTooLong)
        assertNull(ui.wifiDirectFallbackNotice)
        assertFalse(ui.showHotspotFallbackActions)
        assertEquals(0, ui.pendingHotspotSettingsRedirect)

        val cp = CarPlayAdapterState()
        assertFalse(cp.wifiDirectFallbackRequired)
        assertNull(cp.wifiDirectFallbackMessage)

        val aa = AndroidAutoAdapterState()
        assertFalse(aa.wifiDirectFallbackRequired)
        assertNull(aa.wifiDirectFallbackMessage)
    }
}
