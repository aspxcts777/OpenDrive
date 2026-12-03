package com.andrerinas.openheadunit.aap

enum class HandshakeFailure {
    NONE,
    PEER_SILENT,
    TRANSPORT_ERROR,
    SSL,
    OTHER
}

object HandshakeMessagePolicy {
    fun isLateVersionResponse(header: ByteArray): Boolean =
        header.size >= 6 &&
            header[0] == 0.toByte() &&
            header[4] == 0.toByte() &&
            header[5] == 2.toByte()

    fun versionRequests(isUsb: Boolean): Int = if (isUsb) 3 else 1

    fun isTerminalResponse(frame: ByteArray): Boolean = frame.size >= 6 && frame[0] == 0.toByte() &&
        ((frame[4] == (-1).toByte() && frame[5] == (-1).toByte()) ||
            (frame[4] == 0.toByte() && frame[5] == 15.toByte()))

    fun isReadError(ret: Int, elapsedMs: Long, timeoutMs: Int, timeoutLooksLikeError: Boolean): Boolean =
        ret < 0 && (!timeoutLooksLikeError || elapsedMs * 2 < timeoutMs)

    fun versionFailure(peerSentBytes: Boolean, transportError: Boolean): HandshakeFailure =
        when {
            transportError -> HandshakeFailure.TRANSPORT_ERROR
            !peerSentBytes -> HandshakeFailure.PEER_SILENT
            else -> HandshakeFailure.OTHER
        }
}
