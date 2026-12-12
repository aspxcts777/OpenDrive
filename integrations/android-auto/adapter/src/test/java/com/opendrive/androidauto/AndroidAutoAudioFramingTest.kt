package com.opendrive.androidauto

import com.andrerinas.openheadunit.aap.protocol.proto.Media
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AndroidAutoAudioFramingTest {

    @Test
    fun timestampedAndUntimestampedPcmSlicesAreExtractedCleanly() {
        // MEDIA_MESSAGE_DATA (0) carries an 8-byte presentation timestamp prefix before PCM samples.
        assertEquals(10 to 96, AndroidAutoAudioFraming.extractPcmSlice(Media.MsgType.MEDIA_MESSAGE_DATA_VALUE, 2, 106))
        assertNull(AndroidAutoAudioFraming.extractPcmSlice(Media.MsgType.MEDIA_MESSAGE_DATA_VALUE, 2, 10))

        // MEDIA_MESSAGE_CODEC_CONFIG (1) on PCM audio carries untimestamped PCM starting at dataOffset.
        assertEquals(2 to 104, AndroidAutoAudioFraming.extractPcmSlice(Media.MsgType.MEDIA_MESSAGE_CODEC_CONFIG_VALUE, 2, 106))
        assertNull(AndroidAutoAudioFraming.extractPcmSlice(Media.MsgType.MEDIA_MESSAGE_CODEC_CONFIG_VALUE, 2, 2))
    }

    @Test
    fun loopbackHeadunitServerSkipsOsAudioFocusToAvoidSelfMutingPlayback() {
        assertFalse(
            AndroidAutoAudioFraming.shouldRequestOsAudioFocus(
                audioFocusEnabled = true,
                transport = AndroidAutoTransportMode.HEADUNIT_SERVER_TCP,
                targetIp = "127.0.0.1"
            )
        )
        assertTrue(AndroidAutoAudioFraming.isLoopbackTcp(AndroidAutoTransportMode.HEADUNIT_SERVER_TCP, "127.0.0.1"))
        assertFalse(AndroidAutoAudioFraming.isLoopbackTcp(AndroidAutoTransportMode.HEADUNIT_SERVER_TCP, "192.168.43.1"))
        assertFalse(
            AndroidAutoAudioFraming.shouldRequestOsAudioFocus(
                audioFocusEnabled = true,
                transport = AndroidAutoTransportMode.HEADUNIT_SERVER_TCP,
                targetIp = " localhost "
            )
        )
        assertTrue(
            AndroidAutoAudioFraming.shouldRequestOsAudioFocus(
                audioFocusEnabled = true,
                transport = AndroidAutoTransportMode.HEADUNIT_SERVER_TCP,
                targetIp = "192.168.43.1"
            )
        )
        assertTrue(
            AndroidAutoAudioFraming.shouldRequestOsAudioFocus(
                audioFocusEnabled = true,
                transport = AndroidAutoTransportMode.WIRED_USB,
                targetIp = "127.0.0.1"
            )
        )
    }
}
