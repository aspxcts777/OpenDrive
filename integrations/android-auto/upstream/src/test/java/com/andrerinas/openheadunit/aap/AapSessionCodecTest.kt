package com.andrerinas.openheadunit.aap

import com.andrerinas.openheadunit.connection.projection.ProjectionConnection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLContext

class AapSessionCodecTest {

    @Test
    fun silentPeerFailsInVersionNegotiationWithoutEnteringTlsStage() {
        val now = AtomicLong(1_000L)
        val conn = FakeProjectionConnection { _, _, _ ->
            now.addAndGet(5_000L)
            0
        }
        val ssl = AapSslContext(SSLContext.getDefault(), now::get)
        val codec = AapSessionCodec(conn, ssl, nowMillis = now::get)
        var tlsEntered = false

        val result = codec.performHandshake(1, 6, isRetired = { false }) {
            tlsEntered = true
        }

        assertNull(result)
        assertFalse(tlsEntered)
        assertEquals(HandshakeFailure.PEER_SILENT, codec.lastFailure)
        assertNotNull(codec.lastErrorDetail)
    }

    @Test
    fun tlsStageStartsAfterVersionResponseAndAbortsWhenRetired() {
        val now = AtomicLong(1_000L)
        val retired = AtomicBoolean(false)
        val versionResponse = byteArrayOf(
            0, 3, 0, 8, // channel 0, flags 3, len 8
            0, 2,       // MESSAGE_VERSION_RESPONSE (2)
            0, 1,       // major 1
            0, 6,       // minor 6
            0, 0        // STATUS_SUCCESS (0)
        )
        var readIndex = 0
        val conn = FakeProjectionConnection { buf, len, _ ->
            if (readIndex < versionResponse.size) {
                val count = minOf(len, versionResponse.size - readIndex)
                versionResponse.copyInto(buf, 0, readIndex, readIndex + count)
                readIndex += count
                count
            } else {
                // Simulate ClientHello sent and caller cancelling while waiting for ServerHello.
                retired.set(true)
                0
            }
        }
        val ssl = AapSslContext(SSLContext.getDefault(), now::get)
        val codec = AapSessionCodec(conn, ssl, nowMillis = now::get)
        var tlsEntered = false

        val result = codec.performHandshake(1, 6, isRetired = { retired.get() }) {
            tlsEntered = true
        }

        assertNull(result)
        assertTrue(tlsEntered)
        assertEquals(HandshakeFailure.SSL, codec.lastFailure)
        assertTrue(conn.sentFrames.size >= 2)
        // First outbound frame is GAL VersionRequest; second outbound frame is ClientHello on ch=0 type=3.
        val tlsFrame = conn.sentFrames[1]
        assertEquals(0, tlsFrame[0].toInt())
        assertEquals(3, tlsFrame[1].toInt())
        assertEquals(0, tlsFrame[4].toInt())
        assertEquals(3, tlsFrame[5].toInt())
    }

    private class FakeProjectionConnection(
        private val onRecv: (ByteArray, Int, Int) -> Int
    ) : ProjectionConnection {
        val sentFrames = mutableListOf<ByteArray>()
        private val transcript = ByteArrayOutputStream()

        override val type = ProjectionConnection.Type.WIFI
        override val isConnected: Boolean = true
        override val isSingleMessage: Boolean = false

        override suspend fun connect(): Boolean = true

        override fun disconnect() {}

        override fun sendBlocking(buf: ByteArray, length: Int, timeout: Int): Int {
            val copy = buf.copyOfRange(0, length)
            sentFrames += copy
            transcript.write(copy)
            return length
        }

        override fun recvBlocking(buf: ByteArray, length: Int, timeout: Int, readFully: Boolean): Int =
            onRecv(buf, length, timeout)
    }
}
