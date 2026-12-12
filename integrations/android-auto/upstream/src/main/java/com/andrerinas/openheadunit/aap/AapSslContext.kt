package com.andrerinas.openheadunit.aap

import android.os.SystemClock
import com.andrerinas.openheadunit.aap.protocol.messages.Messages
import com.andrerinas.openheadunit.connection.projection.ProjectionConnection
import com.andrerinas.openheadunit.ssl.ConscryptInitializer
import com.andrerinas.openheadunit.ssl.NoCheckTrustManager
import com.andrerinas.openheadunit.ssl.SingleKeyKeyManager
import com.andrerinas.openheadunit.utils.AppLog
import com.andrerinas.openheadunit.utils.AuditReportPolicy
import java.nio.ByteBuffer
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult
import javax.net.ssl.SSLException

class AapSslContext internal constructor(
    private val sslContext: SSLContext,
    private val nowMillis: () -> Long = SystemClock::elapsedRealtime
) : AapSsl {
    constructor(keyManager: SingleKeyKeyManager) : this(createSslContext(keyManager))

    fun newSession(): AapSslContext = AapSslContext(sslContext, nowMillis)

    private lateinit var sslEngine: SSLEngine
    private lateinit var txBuffer: ByteBuffer
    private lateinit var rxBuffer: ByteBuffer
    private lateinit var applicationPump: TlsApplicationPump
    private val controlRecords = java.util.ArrayDeque<ByteArray>()
    private var controlRecordBytes = 0
    @Volatile private var controlRecordListener: (() -> Unit)? = null

    @Volatile var isUserDisconnect = false
    @Volatile var onPeerClose: (() -> Unit)? = null
    @Volatile var lastHandshakeError: String? = null
        private set

    override fun performHandshake(connection: ProjectionConnection): Boolean =
        performHandshake(connection) { false }

    fun performHandshake(
        connection: ProjectionConnection,
        isRetired: () -> Boolean
    ): Boolean {
        lastHandshakeError = null
        if (prepare() < 0) {
            lastHandshakeError = "Failed to initialize SSLEngine"
            return false
        }

        var pendingTlsData = ByteArray(0)
        val frames = HandshakeFrameReader(
            nowMillis,
            if (connection.type == ProjectionConnection.Type.USB) 100 else 1
        ) { bytes, length, timeout ->
            if (isRetired() || !connection.isConnected) -1
            else connection.recvBlocking(bytes, length, timeout, false)
        }

        val deadline = nowMillis() + SSL_HANDSHAKE_TIMEOUT_MS

        return try {
            while (getHandshakeStatus() != SSLEngineResult.HandshakeStatus.FINISHED &&
                getHandshakeStatus() != SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING
            ) {
                if (isRetired() || !connection.isConnected) {
                    lastHandshakeError = "Connection closed during TLS handshake"
                    AppLog.w("SSL Handshake: Aborted (retired/disconnected)")
                    return false
                }
                if (nowMillis() >= deadline) {
                    lastHandshakeError = "TLS handshake timed out after ${SSL_HANDSHAKE_TIMEOUT_MS / 1000}s"
                    AppLog.e("SSL Handshake: Timed out after ${SSL_HANDSHAKE_TIMEOUT_MS}ms")
                    return false
                }

                when (getHandshakeStatus()) {
                    SSLEngineResult.HandshakeStatus.NEED_UNWRAP -> {
                        if (pendingTlsData.isEmpty()) {
                            val messageData = readAapMessage(frames, deadline, connection, isRetired) ?: return false
                            pendingTlsData = messageData
                        }

                        rxBuffer.clear()
                        val data = ByteBuffer.wrap(pendingTlsData)
                        val result = sslEngine.unwrap(data, rxBuffer)
                        runDelegatedTasks(result, sslEngine)

                        when (result.status) {
                            SSLEngineResult.Status.OK -> {
                                pendingTlsData = if (data.hasRemaining()) {
                                    ByteArray(data.remaining()).also { data.get(it) }
                                } else {
                                    ByteArray(0)
                                }
                            }
                            SSLEngineResult.Status.BUFFER_UNDERFLOW -> {
                                val nextMessage = readAapMessage(frames, deadline, connection, isRetired) ?: return false
                                pendingTlsData += nextMessage
                            }
                            SSLEngineResult.Status.BUFFER_OVERFLOW -> {
                                val appSize = (sslEngine.handshakeSession ?: sslEngine.session).applicationBufferSize
                                val grown = maxOf(rxBuffer.capacity() * 2, appSize + 50)
                                rxBuffer = ByteBuffer.allocateDirect(grown)
                                plaintextBuffer = ByteArray(rxBuffer.capacity())
                            }
                            else -> {
                                lastHandshakeError = "TLS unwrap failed (${result.status})"
                                AppLog.e("SSL Handshake: unwrap failed with status ${result.status}")
                                return false
                            }
                        }
                    }

                    SSLEngineResult.HandshakeStatus.NEED_WRAP -> {
                        val handshakeData = handshakeRead()
                        if (handshakeData.isNotEmpty()) {
                            val bio = Messages.createRawMessage(0, 3, 3, handshakeData)
                            if (connection.sendBlocking(bio, bio.size, 2000) != bio.size) {
                                lastHandshakeError = "Failed to send TLS handshake frame"
                                AppLog.e("SSL Handshake: Send failed")
                                return false
                            }
                        }
                    }

                    SSLEngineResult.HandshakeStatus.NEED_TASK -> {
                        runDelegatedTasks()
                    }

                    else -> {
                        val status = getHandshakeStatus()
                        lastHandshakeError = "Unexpected TLS state ($status)"
                        AppLog.e("SSL Handshake: Unexpected status $status")
                        return false
                    }
                }
            }
            true
        } catch (e: Exception) {
            lastHandshakeError = e.message ?: e.javaClass.simpleName
            AppLog.e("SSL Handshake failed", e)
            false
        }
    }

    private fun readAapMessage(
        frames: HandshakeFrameReader,
        deadline: Long,
        connection: ProjectionConnection,
        isRetired: () -> Boolean
    ): ByteArray? {
        while (nowMillis() < deadline) {
            if (isRetired() || !connection.isConnected) {
                lastHandshakeError = "Peer closed connection during TLS handshake"
                AppLog.w("SSL Handshake: Peer closed connection while awaiting TLS frame")
                return null
            }
            val frame = frames.readFrame(deadline) ?: break
            if (HandshakeMessagePolicy.isLateVersionResponse(frame)) {
                if (AapVersionNegotiation.parse(frame, frame.size)?.accepted != true) {
                    lastHandshakeError = "Peer rejected AAP version"
                    AppLog.e("SSL Handshake: invalid late VERSION_RESPONSE")
                    return null
                }
                continue
            }
            if (frame[0] != 0.toByte() || frame[4] != 0.toByte() || frame[5] != 3.toByte()) {
                val channel = frame[0].toInt() and 0xFF
                val msgType = ((frame[4].toInt() and 0xFF) shl 8) or (frame[5].toInt() and 0xFF)
                lastHandshakeError = "Unexpected AAP message during TLS (ch=$channel, type=$msgType)"
                AppLog.e("SSL Handshake: expected channel 0 SSL_HANDSHAKE message, got ch=$channel type=$msgType")
                return null
            }
            return frame.copyOfRange(6, frame.size)
        }
        if (nowMillis() >= deadline) {
            lastHandshakeError = "Timed out waiting for peer TLS handshake"
            AppLog.e("SSL Handshake: receive deadline expired")
        } else if (isRetired()) {
            lastHandshakeError = "Connection closed during TLS handshake"
            AppLog.w("SSL Handshake: aborted by caller during receive")
        } else if (!connection.isConnected) {
            lastHandshakeError =
                "Peer closed connection during TLS handshake (if Android Auto showed Error 7, import a trusted AA cert/key in Settings)"
            AppLog.w("SSL Handshake: peer closed TCP connection during TLS handshake")
        } else {
            lastHandshakeError = "No TLS handshake response from peer"
            AppLog.e("SSL Handshake: receive ended without complete TLS frame")
        }
        return null
    }

    private fun prepare(): Int {
        sslEngine = sslContext.createSSLEngine("android-auto", 5277).apply {
            useClientMode = true
            session.also {
                val appBufferMax = it.applicationBufferSize
                val netBufferMax = it.packetBufferSize
                txBuffer = ByteBuffer.allocateDirect(netBufferMax)
                rxBuffer = ByteBuffer.allocateDirect(Messages.DEF_BUFFER_LENGTH.coerceAtLeast(appBufferMax + 50))
                plaintextBuffer = ByteArray(rxBuffer.capacity())
            }
        }
        controlRecords.clear()
        controlRecordBytes = 0
        sslEngine.beginHandshake()
        return 0
    }

    override fun postHandshakeReset() {
        applicationPump = TlsApplicationPump(sslEngine)
        txBuffer.clear()
        rxBuffer.clear()
    }

    override fun release() {
        synchronized(this) {
            controlRecordListener = null
            onPeerClose = null
            controlRecords.clear()
            controlRecordBytes = 0
        }
    }

    private fun getHandshakeStatus(): SSLEngineResult.HandshakeStatus = sslEngine.handshakeStatus

    private fun runDelegatedTasks() {
        if (sslEngine.handshakeStatus === SSLEngineResult.HandshakeStatus.NEED_TASK) {
            var runnable: Runnable? = sslEngine.delegatedTask
            while (runnable != null) {
                runnable.run()
                runnable = sslEngine.delegatedTask
            }
        }
    }

    private fun handshakeRead(): ByteArray {
        while (true) {
            txBuffer.clear()
            val result = sslEngine.wrap(emptyArray(), txBuffer)
            runDelegatedTasks(result, sslEngine)
            if (result.status == SSLEngineResult.Status.BUFFER_OVERFLOW) {
                val netSize = (sslEngine.handshakeSession ?: sslEngine.session).packetBufferSize
                val grown = maxOf(txBuffer.capacity() * 2, netSize + 64)
                txBuffer = ByteBuffer.allocateDirect(grown)
                continue
            }
            val resultBuffer = ByteArray(result.bytesProduced())
            txBuffer.flip()
            txBuffer.get(resultBuffer)
            return resultBuffer
        }
    }

    private lateinit var plaintextBuffer: ByteArray
    private val plaintextHolder = ByteArrayWithLimit(ByteArray(0), 0)
    private var zeroUnwrapReports = 0
    private var zeroUnwrapLastLogMs = 0L

    override fun decrypt(start: Int, length: Int, buffer: ByteArray): ByteArrayWithLimit? {
        var zeroProduceLine: String? = null
        val decrypted = synchronized(this) {
            if (!::sslEngine.isInitialized || !::rxBuffer.isInitialized || !::plaintextBuffer.isInitialized) {
                return null
            }
            try {
                rxBuffer.clear()
                val encrypted = ByteBuffer.wrap(buffer, start, length)
                applicationPump.unwrap(encrypted, rxBuffer) { record ->
                    if (controlRecordBytes + record.size > TlsApplicationPump.MAX_ENCRYPTED_BODY) {
                        throw SSLException("TLS control output queue exceeded its limit")
                    }
                    controlRecords.addLast(record)
                    controlRecordBytes += record.size
                }
                val produced = rxBuffer.position()
                if (produced == 0 && length > 0) {
                    val now = SystemClock.elapsedRealtime()
                    if (AuditReportPolicy.shouldReport(zeroUnwrapReports, zeroUnwrapLastLogMs, now)) {
                        zeroProduceLine = "SSL Decrypt: no application data after consuming $length bytes"
                        zeroUnwrapReports++
                        zeroUnwrapLastLogMs = now
                    }
                }
                if (produced > plaintextBuffer.size) {
                    plaintextBuffer = ByteArray(produced)
                }
                rxBuffer.flip()
                rxBuffer.get(plaintextBuffer, 0, produced)
                plaintextHolder.data = plaintextBuffer
                plaintextHolder.limit = produced
                plaintextHolder
            } catch (e: Exception) {
                val isAapCloseSentinel = length >= 16 && (0 until 16).all { buffer[start + it] == 0xFF.toByte() }
                val isTlsCloseNotify = sslEngine.isInboundDone ||
                    (e.message?.contains("returned CLOSED") == true)
                if (isAapCloseSentinel || isTlsCloseNotify) {
                    isUserDisconnect = true
                    onPeerClose?.invoke()
                }
                if (!isUserDisconnect) {
                    AppLog.e("SSL Decrypt failed", e)
                    throw SSLException("TLS application input failed", e)
                }
                null
            }
        }
        zeroProduceLine?.let { AppLog.w(it) }
        if (decrypted != null && synchronized(this) { controlRecords.isNotEmpty() }) {
            controlRecordListener?.invoke()
        }
        return decrypted
    }

    override fun encrypt(offset: Int, length: Int, buffer: ByteArray): ByteArrayWithLimit? {
        synchronized(this) {
            if (!::sslEngine.isInitialized || !::txBuffer.isInitialized) return null
            return try {
                val encrypted = applicationPump.wrap(ByteBuffer.wrap(buffer, offset, length))
                val resultBuffer = ByteArray(offset + encrypted.size)
                encrypted.copyInto(resultBuffer, offset)
                ByteArrayWithLimit(resultBuffer, resultBuffer.size)
            } catch (e: Exception) {
                AppLog.e("SSL Encrypt failed", e)
                null
            }
        }
    }

    override fun setControlRecordListener(listener: (() -> Unit)?) {
        controlRecordListener = listener
    }

    override fun drainControlRecords(): List<ByteArray> = synchronized(this) {
        controlRecords.toList().also {
            controlRecords.clear()
            controlRecordBytes = 0
        }
    }

    private fun runDelegatedTasks(result: SSLEngineResult, engine: SSLEngine) {
        if (result.handshakeStatus === SSLEngineResult.HandshakeStatus.NEED_TASK) {
            var runnable: Runnable? = engine.delegatedTask
            while (runnable != null) {
                runnable.run()
                runnable = engine.delegatedTask
            }
        }
    }

    companion object {
        private const val SSL_HANDSHAKE_TIMEOUT_MS = 15_000L

        private fun createSslContext(keyManager: SingleKeyKeyManager): SSLContext {
            ConscryptInitializer.initialize()
            val providerName = ConscryptInitializer.getProviderName()
            val sslContext = if (providerName != null) {
                runCatching { SSLContext.getInstance("TLS", providerName) }
                    .getOrElse { SSLContext.getInstance("TLS") }
            } else {
                SSLContext.getInstance("TLS")
            }
            return sslContext.apply {
                init(arrayOf(keyManager), arrayOf(NoCheckTrustManager()), null)
            }
        }
    }
}
