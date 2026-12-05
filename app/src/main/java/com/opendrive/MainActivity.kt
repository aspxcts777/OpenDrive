package com.opendrive

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.opendrive.session.OpenDriveSessionCoordinator
import com.opendrive.ui.home.HomeScreen
import com.opendrive.ui.projection.ProjectionScreen
import com.opendrive.ui.settings.SettingsScreen
import com.opendrive.usb.UsbPermissionReceiver

class MainActivity : ComponentActivity() {
    private lateinit var coordinator: OpenDriveSessionCoordinator
    private lateinit var usbReceiver: UsbPermissionReceiver

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        coordinator.refreshHardwareInventory()
    }

    private val pickCarPlayCert = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        persistAndApplyUri(uri) { s, u -> s.copy(carPlayLocalCertUri = u) }
    }

    private val pickCarPlayKey = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        persistAndApplyUri(uri) { s, u -> s.copy(carPlayLocalKeyUri = u) }
    }

    private val pickAaCert = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        persistAndApplyUri(uri) { s, u -> s.copy(aaClientCertUri = u) }
    }

    private val pickAaKey = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        persistAndApplyUri(uri) { s, u -> s.copy(aaClientKeyUri = u) }
    }

    private val pickOemIcon = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            coordinator.importOemIcon(uri)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        coordinator = OpenDriveSessionCoordinator.get(this)

        usbReceiver = UsbPermissionReceiver(
            onAttached = coordinator::handleUsbAttached,
            onDetached = coordinator::handleUsbDetached,
            onPermissionResult = coordinator::handleUsbPermissionResult
        )
        usbReceiver.register(this)

        permissionLauncher.launch(coordinator.wifiDirectManager.requiredRuntimePermissions())
        coordinator.handleLaunchIntent(intent)
        applyImmersiveFullscreen()

        setContent {
            val uiState by coordinator.uiState.collectAsState()
            var showSettings by remember { mutableStateOf(false) }

            val activeMode = uiState.activeMode
            LaunchedEffect(activeMode != null) {
                if (activeMode != null) {
                    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                } else {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
            }
            when {
                showSettings -> {
                    SettingsScreen(
                        settings = uiState.settings,
                        sessionActive = activeMode != null,
                        rustTelemetry = uiState.rustTelemetry,
                        detectedScreenWidth = uiState.detectedScreenWidth,
                        detectedScreenHeight = uiState.detectedScreenHeight,
                        oemIconBitmap = uiState.oemIconBitmap,
                        onSave = coordinator::updateSettings,
                        onSaveAndReconnect = { updated ->
                            showSettings = false
                            coordinator.saveAndReconnect(updated)
                        },
                        onDisconnect = {
                            showSettings = false
                            coordinator.stopActiveSession()
                        },
                        onPickOemIcon = {
                            launchDocumentPicker(pickOemIcon, "car emblem image", arrayOf("image/*"))
                        },
                        onResetOemIcon = coordinator::resetOemIcon,
                        onPickCarPlayCert = { launchDocumentPicker(pickCarPlayCert, ".p7b certificate") },
                        onPickCarPlayKey = { launchDocumentPicker(pickCarPlayKey, ".pk8 private key") },
                        onScanCarPlayFolder = { coordinator.scanCarPlayCredentials() },
                        onPickAaCert = { launchDocumentPicker(pickAaCert, "Android Auto certificate") },
                        onPickAaKey = { launchDocumentPicker(pickAaKey, "Android Auto private key") },
                        onScanAaFolder = { coordinator.scanAndroidAutoCredentials() },
                        onBack = { showSettings = false }
                    )
                }
                activeMode != null -> {
                    ProjectionScreen(
                        mode = activeMode,
                        uiState = uiState,
                        onAttachSurface = coordinator::attachSurface,
                        onDetachSurface = coordinator::detachSurface,
                        onTouchEvent = coordinator::dispatchTouch,
                        onCancelTouch = coordinator::cancelTouch,
                        onRecoverSession = coordinator::requestRecoveryOrKeyframe,
                        onOpenSettings = { showSettings = true },
                        onExit = coordinator::stopActiveSession
                    )
                }
                else -> {
                    HomeScreen(
                        uiState = uiState,
                        onStartCarPlay = { transport -> coordinator.startCarPlay(transport) },
                        onStartAndroidAuto = { transport -> coordinator.startAndroidAuto(transport) },
                        onRequestUsbPermission = { dev -> coordinator.usbManager.requestPermission(dev.device) },
                        onRefreshDevices = coordinator::refreshHardwareInventory,
                        onOpenSettings = { showSettings = true }
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        coordinator.handleLaunchIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        applyImmersiveFullscreen()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            applyImmersiveFullscreen()
        }
    }

    private fun applyImmersiveFullscreen() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                    View.SYSTEM_UI_FLAG_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                    View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                )
        }
    }

    override fun onDestroy() {
        usbReceiver.unregister(this)
        super.onDestroy()
    }

    private fun launchDocumentPicker(
        launcher: ActivityResultLauncher<Array<String>>,
        label: String,
        mimeTypes: Array<String> = arrayOf("*/*")
    ) {
        val probe = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = mimeTypes.firstOrNull() ?: "*/*"
        }
        if (probe.resolveActivity(packageManager) == null) {
            coordinator.reportPickerUnavailable(label)
            return
        }
        runCatching {
            launcher.launch(mimeTypes)
        }.onFailure {
            coordinator.reportPickerUnavailable(label)
        }
    }

    private fun persistAndApplyUri(
        uri: Uri?,
        transform: (com.opendrive.session.OpenDriveSettings, String) -> com.opendrive.session.OpenDriveSettings
    ) {
        if (uri == null) return
        runCatching {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val current = coordinator.uiState.value.settings
        coordinator.updateSettings(transform(current, uri.toString()))
    }
}
