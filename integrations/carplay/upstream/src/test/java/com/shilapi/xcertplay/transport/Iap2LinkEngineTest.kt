package com.shilapi.xcertplay.transport

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

class Iap2LinkEngineTest {
    @Test
    fun respectsPeerMaxOutgoingWindowDuringPostAuthBurst() {
        val accessory = Iap2LinkEngine(Iap2LinkConfig(maxOutgoing = 4, controlSessionVersion = 2))
        val peerSync = Iap2LinkEngine.SynchronizationPayload(
            maxOutgoing = 4,
            maxLength = 65_535,
            retransmissionTimeoutMillis = 2_000,
            acknowledgementTimeoutMillis = 500,
            maxRetransmissions = 3,
            maxAcknowledgements = 3,
            sessions = listOf(Iap2LinkEngine.SessionDescriptor(10, 0, 2)),
        )
        negotiateAsWirelessPeer(accessory, peerSync)

        // Packets 100..102 (Identification + AuthCert + AuthResponse), each acknowledged.
        for (expectedSeq in 100..102) {
            accessory.sendControl(byteArrayOf(expectedSeq.toByte()), 100L)
            val sent = parsePackets(accessory.takeOutput())
            assertEquals(listOf(expectedSeq), sent.map { it.sequence })
            accessory.feed(buildAckPacket(sequence = 2, acknowledgement = expectedSeq), 110L)
        }

        // Send 6 packets back-to-back (5 subscriptions 103..107 + StartHID 108).
        for (i in 103..108) {
            accessory.sendControl(byteArrayOf(i.toByte()), 200L)
        }
        val firstBurst = parsePackets(accessory.takeOutput())
        assertEquals(listOf(103, 104, 105, 106), firstBurst.map { it.sequence })

        // Peer strictly acknowledges 103..106 -> 107 and 108 drain inside the reopened window.
        accessory.feed(buildAckPacket(sequence = 2, acknowledgement = 106), 220L)
        val secondBurst = parsePackets(accessory.takeOutput())
        assertEquals(listOf(107, 108), secondBurst.map { it.sequence })

        accessory.feed(buildAckPacket(sequence = 2, acknowledgement = 108), 240L)
        assertNull(drainDeadReason(accessory))
    }

    @Test
    fun performsAllMaxRetransmissionsAndResetsDeadlineAfterEack() {
        val accessory = Iap2LinkEngine(Iap2LinkConfig(maxOutgoing = 4, controlSessionVersion = 2))
        val peerSync = Iap2LinkEngine.SynchronizationPayload(
            maxOutgoing = 4,
            maxLength = 65_535,
            retransmissionTimeoutMillis = 1_000,
            acknowledgementTimeoutMillis = 500,
            maxRetransmissions = 3,
            maxAcknowledgements = 3,
            sessions = listOf(Iap2LinkEngine.SessionDescriptor(10, 0, 2)),
        )
        negotiateAsWirelessPeer(accessory, peerSync)

        accessory.sendControl(byteArrayOf(0x01), 0L)
        assertEquals(listOf(100), parsePackets(accessory.takeOutput()).map { it.sequence })

        // EACK at t=500ms triggers retry #1 and must push deadline to 1500ms.
        accessory.feed(buildEackPacket(sequence = 2, acknowledgement = 99, missing = listOf(100)), 500L)
        assertEquals(listOf(100), parsePackets(accessory.takeOutput()).map { it.sequence })

        // Advancing to t=1400ms must NOT retransmit yet because EACK reset the deadline to t=1500ms.
        accessory.advanceTime(1_400L)
        assertTrue(parsePackets(accessory.takeOutput()).isEmpty())
        assertNull(drainDeadReason(accessory))

        // Retry #2 at t=1500ms, retry #3 at t=2500ms, then dead after exhausting 3 retransmissions at t=3500ms.
        accessory.advanceTime(1_500L)
        assertEquals(listOf(100), parsePackets(accessory.takeOutput()).map { it.sequence })
        assertNull(drainDeadReason(accessory))

        accessory.advanceTime(2_500L)
        assertEquals(listOf(100), parsePackets(accessory.takeOutput()).map { it.sequence })
        assertNull(drainDeadReason(accessory))

        accessory.advanceTime(3_500L)
        assertEquals("iAP2 packet 100 was not acknowledged", drainDeadReason(accessory))
    }

    @Test
    fun tracksEarliestDeadlineAcrossMultipleUnacknowledgedPackets() {
        val accessory = Iap2LinkEngine(Iap2LinkConfig(maxOutgoing = 4, controlSessionVersion = 2))
        val peerSync = Iap2LinkEngine.SynchronizationPayload(
            maxOutgoing = 4,
            maxLength = 65_535,
            retransmissionTimeoutMillis = 1_000,
            acknowledgementTimeoutMillis = 500,
            maxRetransmissions = 2,
            maxAcknowledgements = 3,
            sessions = listOf(Iap2LinkEngine.SessionDescriptor(10, 0, 2)),
        )
        negotiateAsWirelessPeer(accessory, peerSync)

        accessory.sendControl(byteArrayOf(0x01), 100L) // deadline = 1100
        accessory.sendControl(byteArrayOf(0x02), 600L) // deadline = 1600
        assertEquals(listOf(100, 101), parsePackets(accessory.takeOutput()).map { it.sequence })

        // Earliest unacknowledged packet is 100 (due at 1100ms), not 101 (due at 1600ms).
        assertEquals(1_100L, accessory.nextDeadlineMillis())
        accessory.advanceTime(1_100L)
        val resent = parsePackets(accessory.takeOutput()).map { it.sequence }
        assertEquals(listOf(100), resent)
        assertFalse(Iap2LinkEngine.Event.Dead("iAP2 packet 100 was not acknowledged") == accessory.pollEvent())
    }

    private fun negotiateAsWirelessPeer(
        accessory: Iap2LinkEngine,
        peerSync: Iap2LinkEngine.SynchronizationPayload,
    ) {
        accessory.start(wiredInitiator = false, nowMillis = 0L)
        val marker = accessory.takeOutput() // iAP2 detection marker (0xFF 0x55 0x02 0x00 0xEE 0x10)

        // Peer echoes marker then initiates SYN (seq = 2) -> accessory sends SYN (seq = 99) and ACK(2).
        accessory.feed(marker + buildSynPacket(sequence = 2, acknowledgement = 0, payload = peerSync), 10L)
        val accessoryPackets = parsePackets(accessory.takeOutput())
        assertTrue(accessoryPackets.any { (it.control and 0x80) != 0 && it.sequence == 99 })

        // Peer acknowledges accessory SYN 99 -> link becomes writable.
        accessory.feed(buildAckPacket(sequence = 2, acknowledgement = 99), 20L)
        accessory.takeOutput()
        while (true) {
            val event = accessory.pollEvent() ?: break
            if (event is Iap2LinkEngine.Event.Dead) {
                throw AssertionError("Unexpected dead link during negotiation: ${event.reason}")
            }
        }
    }

    private data class WirePacket(
        val control: Int,
        val sequence: Int,
        val acknowledgement: Int,
        val sessionId: Int,
        val payload: ByteArray,
    )

    private fun parsePackets(bytes: ByteArray): List<WirePacket> {
        val result = ArrayList<WirePacket>()
        var offset = 0
        while (offset + 9 <= bytes.size) {
            if ((bytes[offset].toInt() and 0xff) != 0xff || (bytes[offset + 1].toInt() and 0xff) != 0x5a) {
                offset += 1
                continue
            }
            val length = ((bytes[offset + 2].toInt() and 0xff) shl 8) or (bytes[offset + 3].toInt() and 0xff)
            val payloadLength = (length - 10).coerceAtLeast(0)
            val payload = if (payloadLength > 0 && offset + 9 + payloadLength <= bytes.size) {
                bytes.copyOfRange(offset + 9, offset + 9 + payloadLength)
            } else {
                ByteArray(0)
            }
            result += WirePacket(
                control = bytes[offset + 4].toInt() and 0xff,
                sequence = bytes[offset + 5].toInt() and 0xff,
                acknowledgement = bytes[offset + 6].toInt() and 0xff,
                sessionId = bytes[offset + 7].toInt() and 0xff,
                payload = payload,
            )
            offset += length.coerceAtLeast(9)
        }
        return result
    }

    private fun drainDeadReason(engine: Iap2LinkEngine): String? {
        while (true) {
            when (val event = engine.pollEvent() ?: return null) {
                is Iap2LinkEngine.Event.Dead -> return event.reason
                else -> Unit
            }
        }
    }

    private fun buildSynPacket(
        sequence: Int,
        acknowledgement: Int,
        payload: Iap2LinkEngine.SynchronizationPayload,
    ): ByteArray = encodeLinkPacket(
        control = 0x80,
        sequence = sequence,
        acknowledgement = acknowledgement,
        sessionId = 0,
        payload = payload.encode(),
    )

    private fun buildAckPacket(sequence: Int, acknowledgement: Int): ByteArray = encodeLinkPacket(
        control = 0x40,
        sequence = sequence,
        acknowledgement = acknowledgement,
        sessionId = 0,
        payload = null,
    )

    private fun buildEackPacket(
        sequence: Int,
        acknowledgement: Int,
        missing: List<Int>,
    ): ByteArray = encodeLinkPacket(
        control = 0x60,
        sequence = sequence,
        acknowledgement = acknowledgement,
        sessionId = 0,
        payload = missing.map { it.toByte() }.toByteArray(),
    )

    private fun encodeLinkPacket(
        control: Int,
        sequence: Int,
        acknowledgement: Int,
        sessionId: Int,
        payload: ByteArray?,
    ): ByteArray {
        val length = payload?.size?.plus(10) ?: 9
        val out = ByteArrayOutputStream(length)
        val header = ByteArray(9)
        header[0] = 0xff.toByte()
        header[1] = 0x5a.toByte()
        header[2] = (length ushr 8).toByte()
        header[3] = length.toByte()
        header[4] = control.toByte()
        header[5] = sequence.toByte()
        header[6] = acknowledgement.toByte()
        header[7] = sessionId.toByte()
        header[8] = checksum(header, 8).toByte()
        out.write(header)
        if (payload != null) {
            out.write(payload)
            out.write(checksum(payload, payload.size))
        }
        return out.toByteArray()
    }

    private fun checksum(bytes: ByteArray, count: Int): Int {
        var sum = 0
        for (i in 0 until count) {
            sum = (sum + (bytes[i].toInt() and 0xff)) and 0xff
        }
        return (256 - sum) and 0xff
    }
}
