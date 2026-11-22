package com.opendrive

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.opendrive.nativebridge.NativeEngine
import com.opendrive.ui.home.HomeScreen
import com.opendrive.ui.projection.ProjectionMode
import com.opendrive.ui.projection.ProjectionPlaceholderScreen

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Safely check whether the Rust native library is present yet.
        val engineReady = runCatching { NativeEngine.initialize() }.getOrDefault(false)

        setContent {
            var activeMode by remember { mutableStateOf<ProjectionMode?>(null) }

            val currentMode = activeMode
            if (currentMode == null) {
                HomeScreen(
                    engineReady = engineReady,
                    onLaunchMode = { mode -> activeMode = mode }
                )
            } else {
                ProjectionPlaceholderScreen(
                    mode = currentMode,
                    onExit = { activeMode = null }
                )
            }
        }
    }
}