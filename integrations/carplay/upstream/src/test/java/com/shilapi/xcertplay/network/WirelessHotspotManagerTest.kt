package com.shilapi.xcertplay.network

import android.net.wifi.SoftApConfiguration
import android.net.wifi.p2p.WifiP2pConfig
import com.shilapi.xcertplay.transport.Iap2WirelessSecurity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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
        assertEquals(5955, wifiChannelToFrequencyMhz(1, band = 4))
        assertNull(wifiChannelToFrequencyMhz(1, band = 3)) // Multi-band auto is not 6 GHz.
        assertNull(wifiChannelToFrequencyMhz(0, band = 2))
        assertNull(wifiChannelToFrequencyMhz(36, band = null))
    }

    @Test
    fun legacyHotspotBandUsesItsOwnConstants() {
        assertEquals(2412, wifiChannelToFrequencyMhz(1, legacyHotspotBandToSoftApBand(0)))
        assertEquals(5745, wifiChannelToFrequencyMhz(149, legacyHotspotBandToSoftApBand(1)))
        assertNull(wifiChannelToFrequencyMhz(1, legacyHotspotBandToSoftApBand(-1)))
        assertEquals("2.4 / 5 GHz (auto)", wifiBandLabel(3))
        assertEquals("6 GHz", wifiBandLabel(4))
        assertNull(legacyHotspotBandToSoftApBand(null))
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
        val selected = LocalOnlyHotspotInterfacePolicy.select(
            candidates = listOf(
                LocalOnlyHotspotInterfacePolicy.Candidate(
                    name = "tun0",
                    ipv4 = setOf("10.0.0.1"),
                    bssid = "02:00:00:00:00:01",
                ),
                LocalOnlyHotspotInterfacePolicy.Candidate(
                    name = "ap0",
                    ipv4 = setOf("192.168.43.1"),
                    bssid = "02:00:00:00:00:02",
                ),
            ),
            previousAddresses = emptySet(),
            upstreamInterfaces = setOf("wlan0"),
            configuredBssid = null,
        )

        assertEquals("ap0", selected?.name)
    }

    @Test
    fun supportsAutoAndManualWifiP2pChannelsIncluding24GhzAnd5Ghz() {
        assertEquals(WifiP2pBand.TWO_GHZ, WifiP2pChannels.band(WifiP2pChannels.AUTO_2_4_GHZ))
        assertEquals(WifiP2pBand.FIVE_GHZ, WifiP2pChannels.band(WifiP2pChannels.AUTO_5_GHZ))
        assertNull(WifiP2pChannels.band(WifiP2pChannels.AUTO))
        assertEquals(2437, WifiP2pChannels.frequencyMhz(6))
        assertEquals(5180, WifiP2pChannels.frequencyMhz(36))
        assertTrue(WifiP2pChannels.isValid(WifiP2pChannels.AUTO_2_4_GHZ))
    }
}
