package com.shilapi.xcertplay.network

import android.net.wifi.SoftApConfiguration
import com.shilapi.xcertplay.transport.Iap2WirelessSecurity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WirelessHotspotManagerTest {
    @Test
    fun convertsWifiP2pFrequencyToIap2Channel() {
        assertEquals(1, wifiFrequencyMhzToChannel(2412))
        assertEquals(6, wifiFrequencyMhzToChannel(2437))
        assertEquals(14, wifiFrequencyMhzToChannel(2484))
        assertEquals(36, wifiFrequencyMhzToChannel(5180))
        assertEquals(149, wifiFrequencyMhzToChannel(5745))
        assertEquals(177, wifiFrequencyMhzToChannel(5885))
        assertEquals(1, wifiFrequencyMhzToChannel(5955))
    }

    @Test
    fun rejectsUnsupportedOrInvalidFrequencies() {
        assertNull(wifiFrequencyMhzToChannel(0))
        assertNull(wifiFrequencyMhzToChannel(2413))
        assertNull(wifiFrequencyMhzToChannel(6001))
    }

    @Test
    fun convertsKnownChannelAndBandToFrequency() {
        assertEquals(2412, wifiChannelToFrequencyMhz(1, band = 1))
        assertEquals(5180, wifiChannelToFrequencyMhz(36, band = 2))
        assertEquals(5955, wifiChannelToFrequencyMhz(1, band = 3))
        assertNull(wifiChannelToFrequencyMhz(0, band = 2))
        assertNull(wifiChannelToFrequencyMhz(36, band = null))
    }

    @Test
    fun doesNotReportDesiredChannelWhenAndroidDoesNotExposeOne() {
        assertEquals(
            0,
            observedManualHotspotChannel(
                apChannel = 0,
                connectionFrequencyMHz = null,
                scanFrequencyMHz = null,
                apFrequencyMHz = null,
            ),
        )
    }

    @Test
    fun reportsOnlyAnObservedActiveChannel() {
        assertEquals(
            36,
            observedManualHotspotChannel(
                apChannel = 36,
                connectionFrequencyMHz = null,
                scanFrequencyMHz = null,
                apFrequencyMHz = null,
            ),
        )
        assertEquals(
            44,
            observedManualHotspotChannel(
                apChannel = 0,
                connectionFrequencyMHz = 5220,
                scanFrequencyMHz = null,
                apFrequencyMHz = null,
            ),
        )
    }

    @Test
    fun prefersApInterfaceOverVirtualInterfacesInLocalOnlyHotspotFallback() {
        val selected = selectLocalOnlyHotspotInterfaceName(
            candidates = listOf(
                LocalOnlyInterfaceDescriptor(
                    name = "tun0",
                    hasHotspotAddress = true,
                    hasPrivate192Address = true,
                    hasSiteLocalAddress = true,
                    hasLinkLocalAddress = false,
                ),
                LocalOnlyInterfaceDescriptor(
                    name = "ap0",
                    hasHotspotAddress = true,
                    hasPrivate192Address = true,
                    hasSiteLocalAddress = true,
                    hasLinkLocalAddress = true,
                ),
            ),
            preStartInterfaces = setOf("tun0", "ap0", "wlan0"),
            primaryInterface = "wlan0",
        )

        assertEquals("ap0", selected)
    }

    @Test
    fun mapsWpa3TransitionLocalOnlyHotspotToWpa2ForIap2Compatibility() {
        assertEquals(
            Iap2WirelessSecurity.NONE,
            mapLocalOnlySoftApSecurity(SoftApConfiguration.SECURITY_TYPE_OPEN),
        )
        assertEquals(
            Iap2WirelessSecurity.WPA_WPA2,
            mapLocalOnlySoftApSecurity(SoftApConfiguration.SECURITY_TYPE_WPA2_PSK),
        )
        assertEquals(
            Iap2WirelessSecurity.WPA_WPA2,
            mapLocalOnlySoftApSecurity(SoftApConfiguration.SECURITY_TYPE_WPA3_SAE_TRANSITION),
        )
        assertEquals(
            Iap2WirelessSecurity.WPA3_ONLY,
            mapLocalOnlySoftApSecurity(SoftApConfiguration.SECURITY_TYPE_WPA3_SAE),
        )
    }
}
