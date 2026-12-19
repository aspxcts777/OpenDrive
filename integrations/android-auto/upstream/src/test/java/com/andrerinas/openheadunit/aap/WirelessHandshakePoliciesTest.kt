package com.andrerinas.openheadunit.aap

import com.andrerinas.openheadunit.connection.P2pInterfaceBssid
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WirelessHandshakePoliciesTest {

    @Test
    fun wppHandshakeSendsVersionImmediatelyThenCompletesOnTcpSessionUp() {
        val session = WppHandshakeSession(versionExchangeEnabled = true)
        assertEquals(listOf(WppAction.SendVersionRequest), session.on(WppEvent.SocketReady))
        assertEquals(WppStage.AWAIT_VERSION, session.stage)

        assertEquals(
            listOf(WppAction.SendStartRequest),
            session.on(WppEvent.CredentialsReady).let { emptyList<WppAction>() } +
                session.on(WppEvent.MessageReceived(WppMessageType.VERSION_RESPONSE))
        )
        assertEquals(WppStage.AWAIT_INFO_REQUEST, session.stage)

        assertEquals(
            listOf(WppAction.SendInfoResponse),
            session.on(WppEvent.MessageReceived(WppMessageType.INFO_REQUEST))
        )
        assertEquals(WppStage.SETTLING, session.stage)

        assertEquals(listOf(WppAction.CompleteSuccess), session.on(WppEvent.TcpSessionUp))
        assertEquals(WppStage.DONE, session.stage)
        assertTrue(session.isTerminal())
    }

    @Test
    fun bluetoothWakePolicyProtectsActiveHandsFreeLink() {
        val decision = BluetoothWakePolicy.wakeDecision(
            handsFreeLink = BluetoothWakePolicy.HandsFreeLink.CONNECTED,
            targetLink = BluetoothWakePolicy.TargetLink.CONNECTED,
            userAsked = false
        )
        assertFalse(decision.poke)

        val fallback = BluetoothWakePolicy.wakeDecision(
            handsFreeLink = BluetoothWakePolicy.HandsFreeLink.ABSENT,
            targetLink = BluetoothWakePolicy.TargetLink.ABSENT,
            userAsked = false
        )
        assertTrue(fallback.poke)
    }

    @Test
    fun softApNetworkPolicyExcludesCellularStationAndVirtualInterfaces() {
        val candidates = listOf(
            ApInterfaceCandidate("rmnet_data0", isLoopback = false, isUp = true, siteLocalIpv4 = "10.0.0.2"),
            ApInterfaceCandidate("seth_lte0", isLoopback = false, isUp = true, siteLocalIpv4 = "192.168.10.2"),
            ApInterfaceCandidate("apcli0", isLoopback = false, isUp = true, siteLocalIpv4 = "192.168.1.50"),
            ApInterfaceCandidate("p2p-wlan0-0", isLoopback = false, isUp = true, siteLocalIpv4 = "192.168.49.1"),
            ApInterfaceCandidate("wlan0", isLoopback = false, isUp = true, siteLocalIpv4 = "192.168.1.25"),
            ApInterfaceCandidate("ap0", isLoopback = false, isUp = true, siteLocalIpv4 = "192.168.43.1")
        )
        val picked = SoftApNetworkPolicy.pickApInterface(candidates, stationIpv4 = "192.168.1.25")
        assertEquals("ap0", picked?.name)
    }

    @Test
    fun p2pInterfaceBssidDecodesModifiedEui64AndRejectsPlaceholders() {
        // MAC 02:1A:2B:3C:4D:5E -> EUI-64 flips bit 0x02 => 00:1A:2B:FF:FE:3C:4D:5E
        val eui64 = byteArrayOf(
            0xfe.toByte(), 0x80.toByte(), 0, 0, 0, 0, 0, 0,
            0x00, 0x1a, 0x2b, 0xff.toByte(), 0xfe.toByte(), 0x3c, 0x4d, 0x5e
        )
        assertEquals("02:1A:2B:3C:4D:5E", P2pInterfaceBssid.decode(eui64))

        // Placeholder MAC 02:00:00:00:00:00 must be rejected
        val placeholder = byteArrayOf(
            0xfe.toByte(), 0x80.toByte(), 0, 0, 0, 0, 0, 0,
            0x00, 0x00, 0x00, 0xff.toByte(), 0xfe.toByte(), 0x00, 0x00, 0x00
        )
        assertNull(P2pInterfaceBssid.decode(placeholder))
    }
}
