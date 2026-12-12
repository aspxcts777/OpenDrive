package com.andrerinas.openheadunit.aap

import com.andrerinas.openheadunit.aap.protocol.messages.Messages
import com.andrerinas.openheadunit.connection.projection.ProjectionConnection
import com.andrerinas.openheadunit.ssl.NoCheckTrustManager
import com.andrerinas.openheadunit.ssl.SingleKeyKeyManager
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.X509v3CertificateBuilder
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.math.BigInteger
import java.nio.ByteBuffer
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Date
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngineResult

class AapSslCloseNotifyTest {

    @Test
    fun decryptTreatsPeerTlsCloseNotifyAsCleanDisconnect() {
        val (serverKm, serverSslContext) = buildTestServerSsl()
        val aapSsl = AapSslContext(
            sslContext = SSLContext.getInstance("TLS").apply {
                init(arrayOf(serverKm), arrayOf(NoCheckTrustManager()), null)
            },
            nowMillis = System::currentTimeMillis
        )

        val peerClosed = AtomicBoolean(false)
        aapSsl.onPeerClose = { peerClosed.set(true) }

        val clientToServerOut = PipedOutputStream()
        val clientToServerIn = PipedInputStream(clientToServerOut, 65536)
        val serverToClientOut = PipedOutputStream()
        val serverToClientIn = PipedInputStream(serverToClientOut, 65536)

        val conn = object : ProjectionConnection {
            override val type = ProjectionConnection.Type.WIFI
            @Volatile override var isConnected = true
            override val isSingleMessage = false
            override suspend fun connect(): Boolean = true
            override fun disconnect() {
                isConnected = false
                runCatching { clientToServerOut.close() }
                runCatching { serverToClientIn.close() }
            }
            override fun sendBlocking(buf: ByteArray, length: Int, timeout: Int): Int {
                clientToServerOut.write(buf, 0, length)
                clientToServerOut.flush()
                return length
            }
            override fun recvBlocking(buf: ByteArray, length: Int, timeout: Int, readFully: Boolean): Int {
                var total = 0
                while (total < length) {
                    val n = serverToClientIn.read(buf, total, length - total)
                    if (n < 0) return if (total == 0) -1 else total
                    total += n
                    if (!readFully) break
                }
                return total
            }
        }

        val serverEngine = serverSslContext.createSSLEngine().apply {
            useClientMode = false
            beginHandshake()
        }

        val peerThread = Thread {
            val netOut = ByteBuffer.allocate(serverEngine.session.packetBufferSize)
            val appIn = ByteBuffer.allocate(serverEngine.session.applicationBufferSize + 1024)
            var pending = ByteArray(0)
            while (serverEngine.handshakeStatus != SSLEngineResult.HandshakeStatus.FINISHED &&
                serverEngine.handshakeStatus != SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING
            ) {
                when (serverEngine.handshakeStatus) {
                    SSLEngineResult.HandshakeStatus.NEED_UNWRAP -> {
                        if (pending.isEmpty()) {
                            pending = readSingleHandshakeFrame(clientToServerIn)
                        }
                        val src = ByteBuffer.wrap(pending)
                        appIn.clear()
                        val res = serverEngine.unwrap(src, appIn)
                        pending = if (src.hasRemaining()) {
                            ByteArray(src.remaining()).also { src.get(it) }
                        } else {
                            ByteArray(0)
                        }
                        if (res.status == SSLEngineResult.Status.BUFFER_UNDERFLOW) {
                            pending += readSingleHandshakeFrame(clientToServerIn)
                        }
                    }
                    SSLEngineResult.HandshakeStatus.NEED_WRAP -> {
                        netOut.clear()
                        val res = serverEngine.wrap(ByteBuffer.allocate(0), netOut)
                        if (res.bytesProduced() > 0) {
                            netOut.flip()
                            val tlsBytes = ByteArray(netOut.remaining()).also { netOut.get(it) }
                            val framed = Messages.createRawMessage(0, 3, 3, tlsBytes)
                            serverToClientOut.write(framed)
                            serverToClientOut.flush()
                        }
                    }
                    SSLEngineResult.HandshakeStatus.NEED_TASK -> {
                        var task = serverEngine.delegatedTask
                        while (task != null) {
                            task.run()
                            task = serverEngine.delegatedTask
                        }
                    }
                    else -> break
                }
            }
        }.apply {
            isDaemon = true
            start()
        }

        assertTrue("TLS handshake should succeed", aapSsl.performHandshake(conn))
        peerThread.join(5_000L)
        aapSsl.postHandshakeReset()

        // Generate peer TLS close_notify alert record.
        serverEngine.closeOutbound()
        val closeBuf = ByteBuffer.allocate(serverEngine.session.packetBufferSize)
        serverEngine.wrap(ByteBuffer.allocate(0), closeBuf)
        closeBuf.flip()
        val closeBytes = ByteArray(closeBuf.remaining()).also { closeBuf.get(it) }
        assertTrue(closeBytes.isNotEmpty())

        val result = aapSsl.decrypt(0, closeBytes.size, closeBytes)
        assertNull("close_notify should return null without throwing SSLException", result)
        assertTrue("onPeerClose callback must be invoked", peerClosed.get())
        assertTrue("isUserDisconnect must be marked true", aapSsl.isUserDisconnect)
        conn.disconnect()
    }

    private fun readSingleHandshakeFrame(input: PipedInputStream): ByteArray {
        val header = ByteArray(4)
        var off = 0
        while (off < 4) {
            val n = input.read(header, off, 4 - off)
            if (n < 0) error("Unexpected EOF reading AAP frame header")
            off += n
        }
        val len = ((header[2].toInt() and 0xFF) shl 8) or (header[3].toInt() and 0xFF)
        val payload = ByteArray(len)
        var poff = 0
        while (poff < len) {
            val n = input.read(payload, poff, len - poff)
            if (n < 0) error("Unexpected EOF reading AAP frame payload")
            poff += n
        }
        // Strip 2-byte AAP message type (0x0003 SSL_HANDSHAKE).
        return payload.copyOfRange(2, payload.size)
    }

    private fun buildTestServerSsl(): Pair<SingleKeyKeyManager, SSLContext> {
        val kpg = KeyPairGenerator.getInstance("RSA").apply { initialize(2048, SecureRandom()) }
        val pair = kpg.generateKeyPair()
        val now = System.currentTimeMillis()
        val subject = X500Name("CN=Test AA Phone")
        val builder = X509v3CertificateBuilder(
            subject,
            BigInteger.ONE,
            Date(now - 60_000L),
            Date(now + 86_400_000L),
            subject,
            org.bouncycastle.asn1.x509.SubjectPublicKeyInfo.getInstance(pair.public.encoded)
        )
        val signer = JcaContentSignerBuilder("SHA256withRSA").build(pair.private)
        val cert: X509Certificate = JcaX509CertificateConverter().getCertificate(builder.build(signer))
        val km = SingleKeyKeyManager(cert, pair.private)
        val ctx = SSLContext.getInstance("TLS").apply {
            init(arrayOf(km), arrayOf(NoCheckTrustManager()), null)
        }
        return km to ctx
    }
}
