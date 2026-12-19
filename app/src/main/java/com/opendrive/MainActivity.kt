package com.opendrive

import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.usb.UsbDevice
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.provider.Settings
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
import com.opendrive.androidauto.AndroidAutoTransportMode
import com.opendrive.carplay.CarPlayTransportMode
import com.opendrive.session.OpenDriveSessionCoordinator
import com.opendrive.system.SystemPrerequisitesInspector
import com.opendrive.ui.home.HomeScreen
import com.opendrive.ui.projection.ProjectionMode
import com.opendrive.ui.projection.ProjectionScreen
import com.opendrive.ui.settings.SettingsScreen
import com.opendrive.usb.UsbPermissionReceiver
import com.opendrive.wireless.HeadunitHotspotController

class MainActivity : ComponentActivity() {
    private lateinit var coordinator: OpenDriveSessionCoordinator
    private lateinit var usbReceiver: UsbPermissionReceiver
    private var pendingCarPlayLaunch: Pair<CarPlayTransportMode, UsbDevice?>? = null
    private var pendingResumeAction: (() -> Unit)? = null

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        coordinator.refreshHardwareInventory()
        val action = pendingResumeAction
        pendingResumeAction = null
        action?.invoke()
    }

    private val settingsStepLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        coordinator.refreshHardwareInventory()
        val action = pendingResumeAction
        pendingResumeAction = null
        action?.invoke()
    }

    private val vpnConsentLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val pending = pendingCarPlayLaunch
        pendingCarPlayLaunch = null
        if (pending == null) return@registerForActivityResult
        val (transport, usbDev) = pending
        coordinator.refreshHardwareInventory()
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
        coordinator.tryAutoOpenRememberedDeviceOnLaunch(this)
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
            LaunchedEffect(uiState.pendingHotspotSettingsRedirect) {
                if (uiState.pendingHotspotSettingsRedirect > 0) {
                    coordinator.consumePendingHotspotSettingsRedirect()
                    HeadunitHotspotController.openHotspotSettings(this@MainActivity)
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
                        rustEngineVersion = uiState.rustEngineVersion,
                        detectedScreenWidth = uiState.detectedScreenWidth,
                        detectedScreenHeight = uiState.detectedScreenHeight,
                        oemIconBitmap = uiState.oemIconBitmap,
                        prerequisites = uiState.prerequisites,
                        updateState = uiState.updateState,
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
                                    coordinator.getActiveCarPlayTransport()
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
                        onAudioDspChanged = { preserveSub, subHz, preset, hpf, lpf ->
                            coordinator.updateAudioDsp(
                                preserveSubwoofer = preserveSub,
                                subCutoffHz = subHz,
                                equalizerPreset = preset,
                                highPassHz = hpf,
                                lowPassHz = lpf
                            )
                        },
                        onRequestMissingPermissions = ::requestMissingRuntimePermissions,
                        onEnableBluetooth = { launchEnableBluetooth() },
                        onEnableWifi = { launchEnableWifi() },
                        onEnableLocation = { launchEnableLocation() },
                        onPrepareCarPlayVpn = { launchPrepareVpnOnly() },
                        onOpenAppSettings = { openAppSystemSettings() },
                        onCheckForUpdates = { coordinator.checkForUpdates(manual = true) },
                        onOpenUrl = { url -> openExternalUrl(url) },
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
                        onOpenWifiSettings = {
                            HeadunitHotspotController.openWifiSettings(this@MainActivity)
                        },
                        onOpenHotspotSettings = {
                            HeadunitHotspotController.openHotspotSettings(this@MainActivity)
                        },
                        onSwitchToLocalHotspot = {
                            coordinator.triggerManualHotspotFallback()
                        },
                        onExit = coordinator::stopActiveSession
                    )
                }
                else -> {
                    HomeScreen(
                        uiState = uiState,
                        onStartCarPlay = { transport -> launchCarPlayWithConsent(transport) },
                        onStartAndroidAuto = { transport -> launchAndroidAutoWithPrerequisites(transport) },
                        onRequestUsbPermission = { dev -> coordinator.usbManager.requestPermission(dev.device) },
                        onRefreshDevices = coordinator::refreshHardwareInventory,
                        onConcertHallChanged = coordinator::updateConcertHall,
                        onEqualizerChanged = { preset ->
                            coordinator.updateAudioDsp(equalizerPreset = preset)
                        },
                        onPreserveSubChanged = { preserve ->
                            coordinator.updateAudioDsp(preserveSubwoofer = preserve)
                        },
                        onFixPrerequisites = { fixAllPrerequisites() },
                        onCheckForUpdates = { coordinator.checkForUpdates(manual = true) },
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
        if (transport == CarPlayTransportMode.WIRELESS &&
            coordinator.uiState.value.settings.autoEnablePrerequisites &&
            !ensureWirelessPrerequisites { launchCarPlayWithConsent(transport, usbDevice) }
        ) {
            return
        }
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

    private fun launchAndroidAutoWithPrerequisites(transport: AndroidAutoTransportMode) {
        if (transport == AndroidAutoTransportMode.WIRELESS_NATIVE &&
            coordinator.uiState.value.settings.autoEnablePrerequisites &&
            !ensureWirelessPrerequisites { launchAndroidAutoWithPrerequisites(transport) }
        ) {
            return
        }
        coordinator.startAndroidAuto(transport)
    }

    private fun ensureWirelessPrerequisites(onReadyResume: () -> Unit): Boolean {
        coordinator.refreshHardwareInventory()
        val prereqs = coordinator.uiState.value.prerequisites
        val wirelessPerms = prereqs.missingPermissions.filter { perm ->
            perm != android.Manifest.permission.POST_NOTIFICATIONS
        }
        if (wirelessPerms.isNotEmpty()) {
            pendingResumeAction = onReadyResume
            permissionLauncher.launch(wirelessPerms.toTypedArray())
            return false
        }
        if (prereqs.bluetoothSupported && !prereqs.bluetoothEnabled) {
            if (!SystemPrerequisitesInspector.tryEnableBluetoothSilently(this)) {
                pendingResumeAction = onReadyResume
                launchEnableBluetooth(onReadyResume)
                return false
            }
        }
        if (prereqs.wifiSupported && !prereqs.wifiEnabled) {
            if (!SystemPrerequisitesInspector.tryEnableWifiSilently(this)) {
                pendingResumeAction = onReadyResume
                launchEnableWifi(onReadyResume)
                return false
            }
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU && !prereqs.locationServicesEnabled) {
            pendingResumeAction = onReadyResume
            launchEnableLocation(onReadyResume)
            return false
        }
        return true
    }

    private fun fixAllPrerequisites() {
        coordinator.refreshHardwareInventory()
        val prereqs = coordinator.uiState.value.prerequisites
        if (prereqs.missingPermissions.isNotEmpty()) {
            requestMissingRuntimePermissions()
            return
        }
        if (prereqs.bluetoothSupported && !prereqs.bluetoothEnabled) {
            if (!SystemPrerequisitesInspector.tryEnableBluetoothSilently(this)) {
                launchEnableBluetooth()
            } else {
                coordinator.refreshHardwareInventory()
            }
            return
        }
        if (prereqs.wifiSupported && !prereqs.wifiEnabled) {
            if (!SystemPrerequisitesInspector.tryEnableWifiSilently(this)) {
                launchEnableWifi()
            } else {
                coordinator.refreshHardwareInventory()
            }
            return
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU && !prereqs.locationServicesEnabled) {
            launchEnableLocation()
            return
        }
        if (!prereqs.carPlayVpnPrepared) {
            launchPrepareVpnOnly()
        }
    }

    private fun requestMissingRuntimePermissions() {
        val missing = coordinator.wifiDirectManager.requiredRuntimePermissions()
            .filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
            .toTypedArray()
        if (missing.isNotEmpty()) {
            permissionLauncher.launch(missing)
        } else {
            coordinator.refreshHardwareInventory()
        }
    }

    private fun launchEnableBluetooth(resume: (() -> Unit)? = null) {
        if (SystemPrerequisitesInspector.tryEnableBluetoothSilently(this)) {
            coordinator.refreshHardwareInventory()
            resume?.invoke()
            return
        }
        pendingResumeAction = resume
        runCatching {
            settingsStepLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
        }.onFailure {
            pendingResumeAction = null
            runCatching { startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) }
        }
    }

    private fun launchEnableWifi(resume: (() -> Unit)? = null) {
        if (SystemPrerequisitesInspector.tryEnableWifiSilently(this)) {
            coordinator.refreshHardwareInventory()
            resume?.invoke()
            return
        }
        pendingResumeAction = resume
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            Intent(Settings.Panel.ACTION_WIFI)
        } else {
            Intent(Settings.ACTION_WIFI_SETTINGS)
        }
        runCatching {
            settingsStepLauncher.launch(intent)
        }.onFailure {
            pendingResumeAction = null
            runCatching { startActivity(Intent(Settings.ACTION_WIFI_SETTINGS)) }
        }
    }

    private fun launchEnableLocation(resume: (() -> Unit)? = null) {
        pendingResumeAction = resume
        runCatching {
            settingsStepLauncher.launch(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
        }.onFailure { pendingResumeAction = null }
    }

    private fun launchPrepareVpnOnly() {
        val prepareIntent = VpnService.prepare(this) ?: run {
            coordinator.refreshHardwareInventory()
            return
        }
        runCatching { settingsStepLauncher.launch(prepareIntent) }
    }

    private fun openAppSystemSettings() {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.fromParts("package", packageName, null)
        }
        runCatching { settingsStepLauncher.launch(intent) }
    }

    private fun openExternalUrl(url: String) {
        runCatching {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        }.onFailure {
            coordinator.reportError("Cannot open link: $url")
        }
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
        coordinator.onUiResumed()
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
