package com.opendrive

import com.opendrive.system.DeviceAutoOpenReceiver
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceAutoOpenReceiverTest {
    @Test
    fun deduplicatesBurstEventsForNormalizedMacWithin15Seconds() {
        val base = 100_000L
        assertTrue(DeviceAutoOpenReceiver.tryAcquireBurstSlot("aa:bb:cc:dd:ee:01", base))
        assertFalse(DeviceAutoOpenReceiver.tryAcquireBurstSlot("AA:BB:CC:DD:EE:01", base + 200L))
        assertFalse(DeviceAutoOpenReceiver.tryAcquireBurstSlot(" AA:BB:CC:DD:EE:01 ", base + 14_999L))
        assertTrue(DeviceAutoOpenReceiver.tryAcquireBurstSlot("AA:BB:CC:DD:EE:01", base + 15_000L))
    }
}
