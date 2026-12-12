package com.opendrive.androidauto

import com.andrerinas.openheadunit.aap.protocol.proto.Media

/**
 * Pure framing and loopback-focus helpers for Android Auto PCM audio channels.
 */
internal object AndroidAutoAudioFraming {
    fun extractPcmSlice(msgType: Int, dataOffset: Int, size: Int): Pair<Int, Int>? {
        val payloadLen = size - dataOffset
        if (payloadLen <= 0) return null
        return when (msgType) {
            Media.MsgType.MEDIA_MESSAGE_DATA_VALUE -> {
                if (payloadLen <= 8) null else (dataOffset + 8) to (payloadLen - 8)
            }
            Media.MsgType.MEDIA_MESSAGE_CODEC_CONFIG_VALUE -> dataOffset to payloadLen
            else -> null
        }
    }

    fun shouldRequestOsAudioFocus(
        audioFocusEnabled: Boolean,
        transport: AndroidAutoTransportMode,
        targetIp: String
    ): Boolean {
        if (!audioFocusEnabled) return false
        return !isLoopbackTcp(transport, targetIp)
    }

    fun isLoopbackTcp(transport: AndroidAutoTransportMode, targetIp: String): Boolean {
        if (transport != AndroidAutoTransportMode.HEADUNIT_SERVER_TCP) return false
        val normalized = targetIp.trim().lowercase()
        return normalized == "127.0.0.1" ||
            normalized == "localhost" ||
            normalized == "::1" ||
            normalized == "[::1]"
    }
}
