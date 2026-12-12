package com.opendrive

import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.usb.UsbDevice
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.opendrive.carplay.CarPlayTransportMode
import com.opendrive.session.OpenDriveSessionCoordinator
import com.opendrive.ui.home.HomeScreen
import com.opendrive.ui.projection.ProjectionMode
import com.opendrive.ui.projection.ProjectionScreen
import com.opendrive.ui.settings.SettingsScreen
import com.opendrive.usb.UsbPermissionReceiver

class MainActivity : ComponentActivity() {
    private lateinit var coordinator: OpenDriveSessionCoordinator
    private lateinit var usbReceiver: UsbPermissionReceiver
    private var pendingCarPlayLaunch: Pair<CarPlayTransportMode, UsbDevice?>? = null

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        coordinator.refreshHardwareInventory()
    }

    private val vpnConsentLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val pending = pendingCarPlayLaunch
        pendingCarPlayLaunch = null
        if (pending == null) return@registerForActivityResult
        val (transport, usbDev) = pending
        if (result.resultCode == RESULT_OK || VpnService.prepare(this) == null) {
            coordinator.startCarPlay(transport, usbDev)
        } else {
            coordinator.reportError("VPN permission is required for Wired Apple CarPlay")
        }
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

        val missingPermissions = coordinator.wifiDirectManager.requiredRuntimePermissions()
            .filter { perm ->
                ContextCompat.checkSelfPermission(this, perm) != PackageManager.PERMISSION_GRANTED
            }
            .toTypedArray()
        if (missingPermissions.isNotEmpty()) {
            permissionLauncher.launch(missingPermissions)
        }
        coordinator.handleLaunchIntent(intent)
        applyImmersiveFullscreen()

        setContent {
            val uiState by coordinator.uiState.collectAsState()
            var showSettings by remember { mutableStateOf(false) }
            var settingsFeedback by remember { mutableStateOf<String?>(null) }

            val activeMode = uiState.activeMode
            LaunchedEffect(uiState.pendingCarPlayVpnRequest) {
                if (uiState.pendingCarPlayVpnRequest > 0) {
                    val dev = coordinator.getPendingWiredUsbDevice()
                    coordinator.consumePendingCarPlayVpnRequest()
                    launchCarPlayWithConsent(CarPlayTransportMode.WIRED, dev)
                }
            }
            LaunchedEffect(activeMode != null) {
                if (activeMode != null) {
                    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                } else {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
            }
            BackHandler(enabled = showSettings || activeMode != null) {
                when {
                    showSettings -> {
                        settingsFeedback = null
                        showSettings = false
                    }
                    activeMode != null && uiState.isStreaming -> showSettings = true
                    activeMode != null -> coordinator.stopActiveSession()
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
                        errorMessage = uiState.errorMessage,
                        statusBanner = settingsFeedback,
                        onSave = { updated ->
                            settingsFeedback = null
                            coordinator.updateSettings(updated)
                        },
                        onSaveAndReconnect = { updated ->
                            settingsFeedback = null
                            showSettings = false
                            if (activeMode == ProjectionMode.CARPLAY) {
                                val nextTransport = updated.resolveReconnectCarPlayTransport(
                                    uiState.settings,
                                    updated.carPlayTransport
                                )
                                if (coordinator.requiresCarPlayVpnConsent(nextTransport)) {
                                    coordinator.updateSettings(updated)
                                    launchCarPlayWithConsent(nextTransport, coordinator.getPendingWiredUsbDevice())
                                    return@SettingsScreen
                                }
                            }
                            coordinator.saveAndReconnect(updated)
                        },
                        onDisconnect = {
                            settingsFeedback = null
                            showSettings = false
                            coordinator.stopActiveSession()
                        },
                        onPickOemIcon = {
                            launchDocumentPicker(pickOemIcon, "car emblem image", arrayOf("image/*"))
                        },
                        onResetOemIcon = coordinator::resetOemIcon,
                        onPickCarPlayCert = { launchDocumentPicker(pickCarPlayCert, ".p7b certificate") },
                        onPickCarPlayKey = { launchDocumentPicker(pickCarPlayKey, ".pk8 private key") },
                        onScanCarPlayFolder = {
                            settingsFeedback = coordinator.scanCarPlayCredentials()
                        },
                        onPickAaCert = { launchDocumentPicker(pickAaCert, "Android Auto certificate") },
                        onPickAaKey = { launchDocumentPicker(pickAaKey, "Android Auto private key") },
                        onScanAaFolder = {
                            settingsFeedback = coordinator.scanAndroidAutoCredentials()
                        },
                        onConcertHallChanged = coordinator::updateConcertHall,
                        onBack = {
                            settingsFeedback = null
                            showSettings = false
                        }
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
                        onRecoverSession = {
                            if (activeMode == ProjectionMode.CARPLAY && !uiState.isStreaming &&
                                coordinator.requiresCarPlayVpnConsent()
                            ) {
                                launchCarPlayWithConsent(uiState.settings.carPlayTransport, coordinator.getPendingWiredUsbDevice())
                            } else {
                                coordinator.requestRecoveryOrKeyframe()
                            }
                        },
                        onOpenSettings = {
                            settingsFeedback = null
                            showSettings = true
                        },
                        onExit = coordinator::stopActiveSession
                    )
                }
                else -> {
                    HomeScreen(
                        uiState = uiState,
                        onStartCarPlay = { transport -> launchCarPlayWithConsent(transport) },
                        onStartAndroidAuto = { transport -> coordinator.startAndroidAuto(transport) },
                        onRequestUsbPermission = { dev -> coordinator.usbManager.requestPermission(dev.device) },
                        onRefreshDevices = coordinator::refreshHardwareInventory,
                        onConcertHallChanged = coordinator::updateConcertHall,
                        onOpenSettings = {
                            settingsFeedback = null
                            showSettings = true
                        }
                    )
                }
            }
        }
    }

    private fun launchCarPlayWithConsent(transport: CarPlayTransportMode, usbDevice: UsbDevice? = null) {
        if (transport == CarPlayTransportMode.WIRED) {
            val prepareIntent = VpnService.prepare(this)
            if (prepareIntent != null) {
                pendingCarPlayLaunch = transport to usbDevice
                runCatching {
                    vpnConsentLauncher.launch(prepareIntent)
                }.onFailure { err ->
                    pendingCarPlayLaunch = null
                    coordinator.reportError("Cannot request VPN consent: ${err.message ?: err.javaClass.simpleName}")
                }
                return
            }
        }
        coordinator.startCarPlay(transport, usbDevice)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        coordinator.handleLaunchIntent(intent)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (isProjectionForwardedKey(keyCode) &&
            coordinator.uiState.value.activeMode == ProjectionMode.ANDROID_AUTO &&
            event.repeatCount == 0 &&
            coordinator.dispatchAndroidKey(keyCode, isDown = true)
        ) {
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (isProjectionForwardedKey(keyCode) &&
            coordinator.uiState.value.activeMode == ProjectionMode.ANDROID_AUTO &&
            coordinator.dispatchAndroidKey(keyCode, isDown = false)
        ) {
            return true
        }
        return super.onKeyUp(keyCode, event)
    }

    private fun isProjectionForwardedKey(keyCode: Int): Boolean = when (keyCode) {
        KeyEvent.KEYCODE_VOLUME_UP,
        KeyEvent.KEYCODE_VOLUME_DOWN,
        KeyEvent.KEYCODE_VOLUME_MUTE,
        KeyEvent.KEYCODE_POWER,
        KeyEvent.KEYCODE_BACK,
        KeyEvent.KEYCODE_HOME,
        KeyEvent.KEYCODE_APP_SWITCH -> false
        else -> true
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
        val readable = runCatching {
            contentResolver.openInputStream(uri)?.use { it.read() != -2 } ?: false
        }.getOrDefault(false)
        if (!readable) {
            coordinator.reportError("Cannot read selected file URI")
            return
        }
        runCatching {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val current = coordinator.uiState.value.settings
        coordinator.updateSettings(transform(current, uri.toString()))
    }
}
