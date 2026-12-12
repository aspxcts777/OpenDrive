package com.shilapi.xcertplay.airplay

import com.shilapi.xcertplay.media.CarPlayTouchMapper
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class CarPlayMultiTouchTest {

    @Test
    fun touchReportPreservesPointerSlotIdWhenFingerZeroLifts() {
        val report = AirPlayHid.touchReport(
            listOf(AirPlayContact(id = 1, x = 500.0, y = 300.0, down = true))
        )
        assertEquals(12, report.size)

        // Finger slot 0 remains released even though contacts list has only 1 element.
        assertEquals(0, report[0].toInt())
        assertEquals(0, report[1].toInt())
        assertEquals(0, report[2].toInt())
        assertEquals(0, report[3].toInt())
        assertEquals(0, report[4].toInt())
        assertEquals(0, report[5].toInt())

        // Finger slot 1 holds pointer id=1 coordinates (500 = 0x01F4 LE, 300 = 0x012C LE).
        assertEquals(1, report[6].toInt())
        assertEquals(1, report[7].toInt())
        assertArrayEquals(
            byteArrayOf(0xF4.toByte(), 0x01, 0x2C, 0x01),
            report.copyOfRange(8, 12)
        )
    }

    @Test
    fun touchMapperComputesLetterboxedContentRectWithoutStretching() {
        val rect = CarPlayTouchMapper.contentRect(
            viewWidth = 2400,
            viewHeight = 1080,
            streamWidth = 1280,
            streamHeight = 720
        )
        // 16:9 scaled to height 1080 = width 1920, centered horizontally in 2400 -> left=240, right=2160.
        assertEquals(240.0, rect[0], 0.5)
        assertEquals(0.0, rect[1], 0.5)
        assertEquals(1920.0, rect[2], 0.5)
        assertEquals(1080.0, rect[3], 0.5)
    }
}
