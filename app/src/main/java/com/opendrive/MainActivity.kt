package com.opendrive

import android.app.Activity
import android.os.Bundle
import com.opendrive.nativebridge.NativeEngine

class MainActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Temporary smoke test. Replace with the automotive UI.
        val engineReady = runCatching { NativeEngine.initialize() }.getOrDefault(false)
        title = if (engineReady) "OpenDrive — Engine ready" else "OpenDrive — Engine unavailable"
    }
}
