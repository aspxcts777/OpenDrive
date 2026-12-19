package com.andrerinas.openheadunit.connection.usb

import android.os.SystemClock
import java.util.concurrent.ConcurrentHashMap

/**
 * Process-wide USB permission prompt throttle so app-level USB monitors and AA/CarPlay adapters
 * never bombard the user with duplicate OS permission dialogs for the same USB device.
 */
object UsbPermissionThrottle {
    private const val COOLDOWN_MS = 15_000L
    private val lastPromptAtMs = ConcurrentHashMap<Int, Long>()

    fun tryAcquirePrompt(deviceId: Int): Boolean {
        val now = SystemClock.elapsedRealtime()
        val prev = lastPromptAtMs[deviceId] ?: 0L
        if (now - prev < COOLDOWN_MS) return false
        lastPromptAtMs[deviceId] = now
        return true
    }

    fun clear(deviceId: Int) {
        lastPromptAtMs.remove(deviceId)
    }
}
