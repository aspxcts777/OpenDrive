package com.andrerinas.openheadunit.aap

import android.os.SystemClock
import com.andrerinas.openheadunit.aap.protocol.messages.Messages
import com.andrerinas.openheadunit.connection.projection.ProjectionConnection
import com.andrerinas.openheadunit.connection.projection.SocketProjectionConnection
import com.andrerinas.openheadunit.utils.AppLog
import com.andrerinas.openheadunit.utils.Utils
import com.google.protobuf.Message
import java.io.IOException
import java.nio.ByteBuffer

/**
 * Public AAP framing, TLS handshake, encryption, and reassembly bridge over open-headunit's
 * protocol implementation.
 */
class AapSessionCodec internal constructor(
    private val connection: ProjectionConnection,
    private val ssl: AapSslContext,
    private val onPeerClose: () -> Unit = {},
    private val nowMillis: () -> Long = SystemClock::elapsedRealtime
) {
    constructor(
        connection: ProjectionConnection,
        ssl: AapSslContext,
        onPeerClose: () -> Unit = {}
    ) : this(connection, ssl, onPeerClose, SystemClock::elapsedRealtime)
    data class DecodedMessage(
        val channel: Int,
        val flags: Int,
        val type: Int,
        val dataOffset: Int,
        val size: Int,
        val data: ByteArray,
        private val source: AapMessage
    ) {
        fun <T : Message.Builder> parse(builder: T): T = source.parse(builder)

        fun copyPayload(): ByteArray {
            val len = (size - dataOffset).coerceAtLeast(0)
            return data.copyOfRange(dataOffset, dataOffset + len)
        }
    }

    private val writer = AapTlsWriter(ssl) { bytes, len ->
        connection.sendBlocking(bytes, len, 250)
    }

    private val reassembler = AapMessageReassembler(
        onDrop = { AppLog.w("AapSessionCodec: dropped message ($it)") }
    )

    private val isSocket = connection is SocketProjectionConnection
    private val header = AapMessageIncoming.EncryptedHeader()
    private val skipBuffer = ByteArray(4)
    private var msgBuffer = ByteArray(Messages.DEF_BUFFER_LENGTH)
    private val fifo = ByteBuffer.allocate(4 * 1024 * 1024)
    private val recvChunk = ByteArray(Messages.DEF_BUFFER_LENGTH)

    @Volatile
    var lastFailure: HandshakeFailure = HandshakeFailure.OTHER
        private set

    @Volatile
    var lastErrorDetail: String? = null
        private set

    @JvmOverloads
    fun performHandshake(
        major: Int = 1,
        minor: Int = 6,
        isRetired: () -> Boolean = { false },
        onTlsStarted: () -> Unit = {}
    ): AapVersionNegotiation.Result? {
        lastErrorDetail = null
        val isUsb = connection.type == ProjectionConnection.Type.USB
        if (isUsb) SystemClock.sleep(75)

        val frames = HandshakeFrameReader(
            nowMillis,
            if (isUsb) 40 else 1,
            skipEncryptedFrames = true
        ) { bytes, length, timeout ->
            if (isRetired() || !connection.isConnected) -1
            else connection.recvBlocking(bytes, length, timeout, false)
        }

        if (isUsb) {
            val drainDeadline = nowMillis() + 120
            try {
                while (!isRetired() && frames.readFrame(drainDeadline, stopOnIdle = true) != null) {
                    // Drain stale cleartext/encrypted frames from prior session.
                }
            } catch (_: IOException) {
                frames.discardPendingFrame()
            }
            frames.skipPendingFrame()
        }

        val versionReq = Messages.versionRequest(major, minor)
        val attempts = maxOf(HandshakeMessagePolicy.versionRequests(isUsb), if (isUsb) 5 else 2)
        val deadline = nowMillis() + 10_000L
        var negotiated: AapVersionNegotiation.Result? = null

        for (attempt in 1..attempts) {
            if (isRetired() || !connection.isConnected) return null
            val remaining = (deadline - nowMillis()).coerceAtLeast(1L)
            val sent = connection.sendBlocking(versionReq, versionReq.size, minOf(2000L, remaining).toInt())
            if (sent != versionReq.size) {
                lastFailure = HandshakeFailure.TRANSPORT_ERROR
                lastErrorDetail = "Failed to send GAL version request"
                if (isUsb && attempt < attempts) {
                    SystemClock.sleep(250)
                    continue
                }
                AppLog.w("AapSessionCodec: failed to send VersionRequest ($sent/${versionReq.size})")
                return null
            }
            val recvDeadline = if (attempt < attempts) minOf(deadline, nowMillis() + 2000L) else deadline
            while (nowMillis() < recvDeadline && !isRetired()) {
                val frame = frames.readFrame(recvDeadline) ?: break
                if (HandshakeMessagePolicy.isTerminalResponse(frame)) {
                    lastFailure = HandshakeFailure.OTHER
                    lastErrorDetail = "Peer closed session during version negotiation"
                    AppLog.w("AapSessionCodec: terminal response received during version negotiation")
                    return null
                }
                if (HandshakeMessagePolicy.isLateVersionResponse(frame)) {
                    val parsed = AapVersionNegotiation.parse(frame, frame.size)
                    if (parsed != null && parsed.accepted) {
                        negotiated = parsed
                        break
                    }
                    lastFailure = HandshakeFailure.OTHER
                    lastErrorDetail = "Incompatible GAL version (${parsed?.statusName ?: "malformed"})"
                    AppLog.w("AapSessionCodec: version negotiation rejected (${lastErrorDetail})")
                    return null
                }
            }
            if (negotiated != null) break
        }

        val versionResult = negotiated ?: run {
            lastFailure = HandshakeFailure.PEER_SILENT
            lastErrorDetail = "No GAL VersionResponse from peer"
            AppLog.w("AapSessionCodec: timed out waiting for GAL VersionResponse")
            return null
        }

        onTlsStarted()
        if (!ssl.performHandshake(connection, isRetired)) {
            lastFailure = HandshakeFailure.SSL
            lastErrorDetail = ssl.lastHandshakeError ?: "TLS handshake failed"
            AppLog.e("AapSessionCodec: AAP TLS handshake failed: $lastErrorDetail")
            return null
        }
        ssl.postHandshakeReset()
        ssl.onPeerClose = onPeerClose
        ssl.setControlRecordListener { writer.flushControl() }

        val statusOk = Messages.statusOk
        val written = connection.sendBlocking(statusOk, statusOk.size, 2000)
        if (written != statusOk.size || !writer.activate()) {
            lastFailure = HandshakeFailure.TRANSPORT_ERROR
            lastErrorDetail = "Failed to send AAP AuthComplete"
            AppLog.w("AapSessionCodec: $lastErrorDetail ($written/${statusOk.size})")
            return null
        }
        lastFailure = HandshakeFailure.NONE
        lastErrorDetail = null
        return versionResult
    }

    fun send(message: AapMessage): Boolean =
        writer.send(message.data, message.size) == AapTlsWriter.Result.SENT

    fun flushControl(): Boolean = writer.flushControl()

    fun retire() {
        writer.retire()
        ssl.release()
    }

    /**
     * Reads and delivers zero or more complete decrypted AAP messages into [onMessage].
     * Returns false when the underlying transport is closed or fatal framing error occurs.
     */
    fun pollMessages(onMessage: (DecodedMessage) -> Unit): Boolean {
        return if (isSocket) {
            pollSingleSocketMessage(onMessage)
        } else {
            pollBulkUsbMessages(onMessage)
        }
    }

    private fun pollSingleSocketMessage(onMessage: (DecodedMessage) -> Unit): Boolean {
        val headerRead = connection.recvBlocking(header.buf, AapMessageIncoming.EncryptedHeader.SIZE, 10_000, true)
        if (headerRead == 0) return connection.isConnected
        if (headerRead != AapMessageIncoming.EncryptedHeader.SIZE) return false
        header.decode()
        if (AapReadRecoveryPolicy.afterHeaderDecoded(header.flags) != AapReadRecoveryPolicy.Outcome.CONTINUE) {
            return false
        }
        var declaredTotal = 0
        if (AapMessageFraming.carriesTotalLength(header.flags)) {
            val totalRead = connection.recvBlocking(skipBuffer, 4, 10_000, true)
            if (totalRead != 4) return false
            declaredTotal = Utils.bytesToInt(skipBuffer, 0, false)
        }
        if (header.enc_len < 0 || header.enc_len > 4 * 1024 * 1024) return false
        if (msgBuffer.size < header.enc_len) {
            msgBuffer = ByteArray(header.enc_len)
        }
        if (header.enc_len > 0) {
            val bodyRead = connection.recvBlocking(msgBuffer, header.enc_len, 10_000, true)
            if (bodyRead != header.enc_len) return false
        }
        val fragment = AapMessageIncoming.decrypt(header, 0, msgBuffer, ssl) ?: return true
        dispatchFragment(fragment, declaredTotal, onMessage)
        return true
    }

    private fun pollBulkUsbMessages(onMessage: (DecodedMessage) -> Unit): Boolean {
        val size = connection.recvBlocking(recvChunk, recvChunk.size, 5000, false)
        if (size < 0) return connection.isConnected
        if (size == 0) return true
        if (fifo.remaining() < size) return false
        fifo.put(recvChunk, 0, size)
        fifo.flip()
        try {
            while (fifo.remaining() >= AapMessageIncoming.EncryptedHeader.SIZE) {
                fifo.mark()
                fifo.get(header.buf, 0, header.buf.size)
                header.decode()
                if (AapReadRecoveryPolicy.afterHeaderDecoded(header.flags) != AapReadRecoveryPolicy.Outcome.CONTINUE) {
                    return false
                }
                var declaredTotal = 0
                if (AapMessageFraming.carriesTotalLength(header.flags)) {
                    if (fifo.remaining() < 4) {
                        fifo.reset()
                        break
                    }
                    fifo.get(skipBuffer, 0, 4)
                    declaredTotal = Utils.bytesToInt(skipBuffer, 0, false)
                }
                if (header.enc_len < 0 || header.enc_len > 4 * 1024 * 1024) return false
                if (fifo.remaining() < header.enc_len) {
                    fifo.reset()
                    break
                }
                if (msgBuffer.size < header.enc_len) {
                    msgBuffer = ByteArray(header.enc_len)
                }
                fifo.get(msgBuffer, 0, header.enc_len)
                val fragment = AapMessageIncoming.decrypt(header, 0, msgBuffer, ssl) ?: continue
                dispatchFragment(fragment, declaredTotal, onMessage)
            }
        } finally {
            fifo.compact()
        }
        return true
    }

    private fun dispatchFragment(
        fragment: AapMessage,
        declaredTotal: Int,
        onMessage: (DecodedMessage) -> Unit
    ) {
        if (fragment.size == 0 && AapMessageFraming.carriesMessageType(fragment.flags.toInt())) return
        val complete = reassembler.accept(fragment, declaredTotal) ?: return
        onMessage(
            DecodedMessage(
                channel = complete.channel,
                flags = complete.flags.toInt() and 0xff,
                type = complete.type,
                dataOffset = complete.dataOffset,
                size = complete.size,
                data = complete.data,
                source = complete
            )
        )
    }
}
