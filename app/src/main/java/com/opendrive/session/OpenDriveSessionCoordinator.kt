package com.opendrive.session

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.hardware.usb.UsbDevice
import android.net.Uri
import android.view.MotionEvent
import android.view.Surface
import androidx.core.content.FileProvider
import com.opendrive.androidauto.AndroidAutoAdapterState
import com.opendrive.androidauto.AndroidAutoCoreStage
import com.opendrive.androidauto.AndroidAutoSessionAdapter
import com.opendrive.androidauto.AndroidAutoTransportMode
import com.opendrive.carplay.CarPlayAdapterState
import com.opendrive.carplay.CarPlayCoreStage
import com.opendrive.carplay.CarPlaySessionAdapter
import com.opendrive.carplay.CarPlayTransportMode
import com.opendrive.nativebridge.NativeEngine
import com.opendrive.ui.projection.ProjectionMode
import com.opendrive.usb.DetectedUsbDevice
import com.opendrive.usb.DetectedUsbRole
import com.opendrive.usb.UsbManager
import com.opendrive.wireless.BluetoothManager
import com.opendrive.wireless.PairedPhoneDevice
import com.opendrive.wireless.WifiDirectCapabilities
import com.opendrive.wireless.WifiDirectManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File

data class OpenDriveUiState(
    val rustEngineReady: Boolean = false,
    val rustEngineVersion: String = "0.1.0",
    val rustTelemetry: String = "",
    val activeMode: ProjectionMode? = null,
    val activeTransportLabel: String = "",
    val connectionStatus: String = "Disconnected",
    val detailText: String = "Connect an iPhone or Android device via USB or start Wireless mode.",
    val isStreaming: Boolean = false,
    val errorMessage: String? = null,
    val carPlayState: CarPlayAdapterState = CarPlayAdapterState(),
    val androidAutoState: AndroidAutoAdapterState = AndroidAutoAdapterState(),
    val usbDevices: List<DetectedUsbDevice> = emptyList(),
    val bondedPhones: List<PairedPhoneDevice> = emptyList(),
    val wifiCapabilities: WifiDirectCapabilities? = null,
    val carPlayCredentialsValid: Boolean = false,
    val carPlayCredentialStatus: String = "",
    val carPlayCertDisplayName: String = "",
    val carPlayKeyDisplayName: String = "",
    val carPlayFolderPath: String = "",
    val detectedScreenWidth: Int = 1920,
    val detectedScreenHeight: Int = 1080,
    val oemIconBitmap: Bitmap? = null,
    val settings: OpenDriveSettings = OpenDriveSettings()
)

/**
 * Central application coordinator wiring Rust `NativeEngine`, USB/Wireless platform managers,
 * `CarPlaySessionAdapter` (xcertplay), and `AndroidAutoSessionAdapter` (open-headunit).
 */
class OpenDriveSessionCoordinator private constructor(context: Context) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    val settingsStore = OpenDriveSettingsStore(appContext)
    val usbManager = UsbManager(appContext)
    val bluetoothManager = BluetoothManager(appContext)
    val wifiDirectManager = WifiDirectManager(appContext)

    private val _uiState = MutableStateFlow(OpenDriveUiState())
    val uiState: StateFlow<OpenDriveUiState> = _uiState.asStateFlow()

    private var activeCarPlayTransport: CarPlayTransportMode? = null
    private var activeAaTransport: AndroidAutoTransportMode? = null

    private val carPlayAdapter = CarPlaySessionAdapter(appContext) { stage, detail, error ->
        if (NativeEngine.isLoaded) {
            NativeEngine.updateCarPlayStage(stage, detail)
            if (stage == CarPlayCoreStage.STREAMING) {
                NativeEngine.onConnectionSucceeded()
            } else if (stage == CarPlayCoreStage.FAILED && error != null) {
                NativeEngine.onConnectionFailed(error)
            }
        }
        refreshTelemetry()
    }

    private val androidAutoAdapter = AndroidAutoSessionAdapter(appContext) { stage, detail, error ->
        if (NativeEngine.isLoaded) {
            NativeEngine.updateAndroidAutoStage(stage, detail)
            if (stage == AndroidAutoCoreStage.STREAMING) {
                NativeEngine.onConnectionSucceeded()
            } else if (stage == AndroidAutoCoreStage.FAILED && error != null) {
                NativeEngine.onConnectionFailed(error)
            }
        }
        refreshTelemetry()
    }

    init {
        val engineReady = NativeEngine.safeInitialize()
        val version = if (engineReady) {
            runCatching { NativeEngine.getEngineVersion() }.getOrDefault("0.1.0")
        } else {
            "0.1.0"
        }
        val loadedSettings = autoImportCredentials(settingsStore.load())
        val (screenW, screenH) = carPlayAdapter.detectNativeDisplaySize()
        val loadedOemIcon = loadOemBitmap(loadedSettings.oemIconPath)
        _uiState.value = _uiState.value.copy(
            rustEngineReady = engineReady,
            rustEngineVersion = version,
            detectedScreenWidth = screenW,
            detectedScreenHeight = screenH,
            oemIconBitmap = loadedOemIcon,
            settings = loadedSettings
        )
        refreshHardwareInventory()
        refreshTelemetry()

        scope.launch {
            carPlayAdapter.state.collect { cp ->
                val cur = _uiState.value
                val active = cur.activeMode == ProjectionMode.CARPLAY
                _uiState.value = cur.copy(
                    carPlayState = cp,
                    connectionStatus = if (active) cp.statusText else cur.connectionStatus,
                    detailText = if (active) cp.detail.ifBlank { cp.hotspotSsid.orEmpty() } else cur.detailText,
                    isStreaming = if (active) cp.streaming else cur.isStreaming,
                    errorMessage = if (active) cp.errorMessage else cur.errorMessage
                )
            }
        }

        scope.launch {
            androidAutoAdapter.state.collect { aa ->
                val cur = _uiState.value
                val active = cur.activeMode == ProjectionMode.ANDROID_AUTO
                _uiState.value = cur.copy(
                    androidAutoState = aa,
                    connectionStatus = if (active) aa.statusText else cur.connectionStatus,
                    detailText = if (active) aa.detail.ifBlank { aa.hotspotSsid.orEmpty() } else cur.detailText,
                    isStreaming = if (active) aa.streaming else cur.isStreaming,
                    errorMessage = if (active) aa.errorMessage else cur.errorMessage
                )
            }
        }
    }

    fun updateSettings(updated: OpenDriveSettings) {
        settingsStore.save(updated)
        _uiState.value = _uiState.value.copy(settings = updated)
    }

    /**
     * Persists updated settings and immediately tears down and rebuilds any active CarPlay or
     * Android Auto session so changed display, codec, wireless, mic, or `.p7b`/`.pk8` settings
     * take effect without exiting the app.
     */
    fun saveAndReconnect(updated: OpenDriveSettings) {
        val previous = _uiState.value.settings
        updateSettings(updated)
        when (_uiState.value.activeMode) {
            ProjectionMode.CARPLAY -> startCarPlay(
                updated.resolveReconnectCarPlayTransport(previous, activeCarPlayTransport)
            )
            ProjectionMode.ANDROID_AUTO -> startAndroidAuto(
                updated.resolveReconnectAndroidAutoTransport(previous, activeAaTransport)
            )
            null -> Unit
        }
    }

    fun scanCarPlayCredentials(): String {
        val current = _uiState.value.settings
        val updated = autoImportCredentials(current, forceRescan = true)
        if (updated != current || (updated.carPlayLocalCertUri.isNotBlank() && updated.carPlayLocalKeyUri.isNotBlank())) {
            updateSettings(updated)
            return "Loaded .p7b/.pk8 credentials"
        }
        return "Place .p7b & .pk8 in assets/mfi or ${preferredCarPlayFolder().absolutePath}"
    }

    fun reportPickerUnavailable(kind: String) {
        _uiState.value = _uiState.value.copy(
            errorMessage = "No system file picker available for $kind."
        )
    }

    fun importOemIcon(uri: Uri) {
        scope.launch(Dispatchers.IO) {
            val saved = runCatching {
                val decoded = appContext.contentResolver.openInputStream(uri)?.use { input ->
                    BitmapFactory.decodeStream(input)
                } ?: return@runCatching null
                val side = minOf(decoded.width, decoded.height).coerceAtLeast(1)
                val x = (decoded.width - side) / 2
                val y = (decoded.height - side) / 2
                val square = if (decoded.width == side && decoded.height == side) {
                    decoded
                } else {
                    Bitmap.createBitmap(decoded, x, y, side, side).also { decoded.recycle() }
                }
                val scaled = if (square.width == 256 && square.height == 256) {
                    square
                } else {
                    Bitmap.createScaledBitmap(square, 256, 256, true).also { square.recycle() }
                }
                val dir = File(appContext.filesDir, "oem").apply { mkdirs() }
                val outFile = File(dir, "oem_icon.png")
                outFile.outputStream().use { out ->
                    scaled.compress(Bitmap.CompressFormat.PNG, 100, out)
                }
                outFile.absolutePath to scaled
            }.getOrNull() ?: return@launch

            val (path, bitmap) = saved
            scope.launch(Dispatchers.Main.immediate) {
                val updated = _uiState.value.settings.copy(oemIconPath = path)
                settingsStore.save(updated)
                _uiState.value = _uiState.value.copy(
                    settings = updated,
                    oemIconBitmap = bitmap
                )
            }
        }
    }

    fun resetOemIcon() {
        val path = _uiState.value.settings.oemIconPath
        if (path.isNotBlank()) {
            runCatching { File(path).delete() }
        }
        runCatching { File(File(appContext.filesDir, "oem"), "oem_icon.png").delete() }
        val updated = _uiState.value.settings.copy(oemIconPath = "")
        settingsStore.save(updated)
        _uiState.value = _uiState.value.copy(
            settings = updated,
            oemIconBitmap = null
        )
    }

    private fun loadOemBitmap(path: String): Bitmap? {
        if (path.isBlank()) return null
        val file = File(path)
        if (!file.isFile) return null
        return runCatching { BitmapFactory.decodeFile(file.absolutePath) }.getOrNull()
    }

    fun refreshHardwareInventory() {
        val usb = usbManager.listDevices()
        val bt = bluetoothManager.bondedDevices()
        val wifi = wifiDirectManager.inspectCapabilities()
        _uiState.value = _uiState.value.copy(
            usbDevices = usb,
            bondedPhones = bt,
            wifiCapabilities = wifi
        )
    }

    fun startCarPlay(transportOverride: CarPlayTransportMode? = null) {
        androidAutoAdapter.stop()
        val settings = _uiState.value.settings
        val transport = transportOverride ?: settings.carPlayTransport
        activeCarPlayTransport = transport
        activeAaTransport = null
        val transportCode = if (transport == CarPlayTransportMode.WIRELESS) {
            NativeEngine.TRANSPORT_WIFI_DIRECT
        } else {
            NativeEngine.TRANSPORT_USB
        }
        if (NativeEngine.isLoaded) {
            NativeEngine.disconnect()
            NativeEngine.onDeviceDetected(NativeEngine.DEVICE_IOS, transportCode)
            NativeEngine.startConnection()
        }
        _uiState.value = _uiState.value.copy(
            activeMode = ProjectionMode.CARPLAY,
            activeTransportLabel = if (transport == CarPlayTransportMode.WIRELESS) "Wireless" else "Wired USB",
            connectionStatus = "Starting Apple CarPlay...",
            detailText = "Credentials: .p7b + .pk8",
            isStreaming = false,
            errorMessage = null
        )
        OpenDriveService.start(appContext, "Apple CarPlay (${transport.name})")
        val result = carPlayAdapter.start(settings.toCarPlayConfig(transport))
        if (result.isFailure) {
            OpenDriveService.stop(appContext)
        }
        refreshTelemetry()
    }

    fun startAndroidAuto(
        transportOverride: AndroidAutoTransportMode? = null,
        usbDevice: UsbDevice? = null
    ) {
        carPlayAdapter.stop()
        val settings = _uiState.value.settings
        val transport = transportOverride ?: settings.aaTransport
        activeAaTransport = transport
        activeCarPlayTransport = null
        val transportCode = when (transport) {
            AndroidAutoTransportMode.WIRED_USB -> NativeEngine.TRANSPORT_USB
            AndroidAutoTransportMode.WIRELESS_NATIVE -> NativeEngine.TRANSPORT_WIFI_DIRECT
            AndroidAutoTransportMode.HEADUNIT_SERVER_TCP -> NativeEngine.TRANSPORT_WIFI_TCP
        }
        if (NativeEngine.isLoaded) {
            NativeEngine.disconnect()
            NativeEngine.onDeviceDetected(NativeEngine.DEVICE_ANDROID, transportCode)
            NativeEngine.startConnection()
        }
        val label = when (transport) {
            AndroidAutoTransportMode.WIRED_USB -> "Wired USB"
            AndroidAutoTransportMode.WIRELESS_NATIVE -> "Wireless Native"
            AndroidAutoTransportMode.HEADUNIT_SERVER_TCP -> "Headunit TCP"
        }
        _uiState.value = _uiState.value.copy(
            activeMode = ProjectionMode.ANDROID_AUTO,
            activeTransportLabel = label,
            connectionStatus = "Starting Android Auto...",
            detailText = label,
            isStreaming = false,
            errorMessage = null
        )
        OpenDriveService.start(appContext, "Android Auto ($label)")
        androidAutoAdapter.start(settings.toAndroidAutoConfig(transport), usbDevice)
        refreshTelemetry()
    }

    fun stopActiveSession() {
        activeCarPlayTransport = null
        activeAaTransport = null
        carPlayAdapter.stop()
        androidAutoAdapter.stop()
        if (NativeEngine.isLoaded) {
            NativeEngine.disconnect()
        }
        OpenDriveService.stop(appContext)
        _uiState.value = _uiState.value.copy(
            activeMode = null,
            activeTransportLabel = "",
            connectionStatus = "Disconnected",
            detailText = "Connect an iPhone or Android device via USB or start Wireless mode.",
            isStreaming = false,
            errorMessage = null
        )
        refreshTelemetry()
    }

    fun attachSurface(surface: Surface, width: Int, height: Int) {
        when (_uiState.value.activeMode) {
            ProjectionMode.CARPLAY -> carPlayAdapter.attachSurface(surface, width, height)
            ProjectionMode.ANDROID_AUTO -> androidAutoAdapter.attachSurface(surface, width, height)
            null -> Unit
        }
    }

    fun detachSurface(surface: Surface) {
        carPlayAdapter.detachSurface(surface)
        androidAutoAdapter.detachSurface(surface)
    }

    fun dispatchTouch(event: MotionEvent, viewWidth: Int, viewHeight: Int): Boolean {
        return when (_uiState.value.activeMode) {
            ProjectionMode.CARPLAY -> carPlayAdapter.dispatchTouch(event, viewWidth, viewHeight)
            ProjectionMode.ANDROID_AUTO -> androidAutoAdapter.dispatchTouch(event, viewWidth, viewHeight)
            null -> false
        }
    }

    fun cancelTouch() {
        when (_uiState.value.activeMode) {
            ProjectionMode.CARPLAY -> carPlayAdapter.cancelTouch()
            ProjectionMode.ANDROID_AUTO -> androidAutoAdapter.cancelTouch()
            null -> Unit
        }
    }

    fun dispatchAndroidKey(keyCode: Int, isDown: Boolean = true): Boolean {
        if (_uiState.value.activeMode != ProjectionMode.ANDROID_AUTO) return false
        return androidAutoAdapter.dispatchKeyCode(keyCode, isDown)
    }

    fun sendAndroidAutoNavigationBarAction(keyCode: Int) {
        if (_uiState.value.activeMode != ProjectionMode.ANDROID_AUTO) return
        androidAutoAdapter.dispatchKeyCode(keyCode, true)
        androidAutoAdapter.dispatchKeyCode(keyCode, false)
    }

    fun toggleNightMode() {
        val next = !_uiState.value.settings.aaNightMode
        updateSettings(_uiState.value.settings.copy(aaNightMode = next))
        androidAutoAdapter.setNightMode(next)
    }

    fun requestRecoveryOrKeyframe() {
        when (_uiState.value.activeMode) {
            ProjectionMode.CARPLAY -> {
                if (!_uiState.value.isStreaming || !carPlayAdapter.requestKeyframe()) {
                    startCarPlay(activeCarPlayTransport ?: _uiState.value.settings.carPlayTransport)
                }
            }
            ProjectionMode.ANDROID_AUTO -> {
                startAndroidAuto(activeAaTransport ?: _uiState.value.settings.aaTransport)
            }
            null -> Unit
        }
    }

    fun handleUsbAttached(device: UsbDevice) {
        refreshHardwareInventory()
        val role = usbManager.classifyDevice(device)
        if (!usbManager.hasPermission(device)) {
            usbManager.requestPermission(device)
            return
        }
        handlePermittedUsbDevice(device, role)
    }

    fun handleUsbPermissionResult(device: UsbDevice, granted: Boolean) {
        refreshHardwareInventory()
        if (!granted) return
        handlePermittedUsbDevice(device, usbManager.classifyDevice(device))
    }

    fun handleUsbDetached(device: UsbDevice) {
        refreshHardwareInventory()
        val role = usbManager.classifyDevice(device)
        if (NativeEngine.isLoaded) {
            val devCode = when (role) {
                DetectedUsbRole.APPLE_IPHONE -> NativeEngine.DEVICE_IOS
                DetectedUsbRole.ANDROID_PHONE -> NativeEngine.DEVICE_ANDROID
                else -> NativeEngine.DEVICE_UNKNOWN
            }
            if (devCode != NativeEngine.DEVICE_UNKNOWN) {
                NativeEngine.onDeviceRemoved(devCode, NativeEngine.TRANSPORT_USB)
            }
        }
        refreshTelemetry()
    }

    fun handleLaunchIntent(intent: Intent?) {
        if (intent == null) return
        if (intent.action == android.hardware.usb.UsbManager.ACTION_USB_DEVICE_ATTACHED) {
            val device = androidx.core.content.IntentCompat.getParcelableExtra(
                intent,
                android.hardware.usb.UsbManager.EXTRA_DEVICE,
                UsbDevice::class.java
            )
            if (device != null) {
                handleUsbAttached(device)
            }
        }
    }

    private fun handlePermittedUsbDevice(device: UsbDevice, role: DetectedUsbRole) {
        if (!_uiState.value.settings.autoConnectUsb) return
        if (_uiState.value.activeMode != null) return
        when (role) {
            DetectedUsbRole.APPLE_IPHONE -> startCarPlay(CarPlayTransportMode.WIRED)
            DetectedUsbRole.ANDROID_PHONE -> startAndroidAuto(AndroidAutoTransportMode.WIRED_USB, device)
            DetectedUsbRole.MFI_CH341_BRIDGE -> {
                if (_uiState.value.activeMode == ProjectionMode.CARPLAY) {
                    carPlayAdapter.reconnectMfi()
                }
            }
            DetectedUsbRole.UNKNOWN -> Unit
        }
    }

    private fun refreshTelemetry() {
        val snapshot = if (NativeEngine.isLoaded) {
            runCatching { NativeEngine.getProtocolTelemetrySnapshot() }.getOrDefault("")
        } else {
            ""
        }
        _uiState.value = _uiState.value.copy(rustTelemetry = snapshot)
    }

    private fun preferredCarPlayFolder(): File {
        val dir = appContext.getExternalFilesDir("carplay") ?: File(appContext.filesDir, "carplay")
        if (!dir.exists()) {
            runCatching { dir.mkdirs() }
        }
        return dir
    }

    private fun autoImportCredentials(
        settings: OpenDriveSettings,
        forceRescan: Boolean = false
    ): OpenDriveSettings {
        val authority = "${appContext.packageName}.fileprovider"
        val assetUris = importFromAssetsMfi(authority)
        val usingAssetManagedCert = settings.carPlayLocalCertUri.isBlank() ||
            settings.carPlayLocalCertUri.contains("/carplay_internal/")
        val usingAssetManagedKey = settings.carPlayLocalKeyUri.isBlank() ||
            settings.carPlayLocalKeyUri.contains("/carplay_internal/")

        var resolvedCert = settings.carPlayLocalCertUri
        var resolvedKey = settings.carPlayLocalKeyUri

        if (assetUris.first != null && (forceRescan || usingAssetManagedCert)) {
            resolvedCert = assetUris.first!!
        }
        if (assetUris.second != null && (forceRescan || usingAssetManagedKey)) {
            resolvedKey = assetUris.second!!
        }

        if (resolvedCert.isBlank() || resolvedKey.isBlank() || forceRescan) {
            val candidates = listOfNotNull(
                appContext.getExternalFilesDir("mfi"),
                appContext.getExternalFilesDir("carplay"),
                File(appContext.filesDir, "mfi"),
                File(appContext.filesDir, "carplay")
            ).distinct()
            var p7bFile: File? = null
            var pk8File: File? = null
            for (dir in candidates) {
                val files = dir.listFiles().orEmpty()
                if (p7bFile == null) {
                    p7bFile = files.firstOrNull { it.isFile && it.name.endsWith(".p7b", ignoreCase = true) }
                }
                if (pk8File == null) {
                    pk8File = files.firstOrNull { it.isFile && it.name.endsWith(".pk8", ignoreCase = true) }
                }
            }
            if (assetUris.first == null && p7bFile != null && (forceRescan || resolvedCert.isBlank())) {
                resolvedCert = runCatching { FileProvider.getUriForFile(appContext, authority, p7bFile).toString() }
                    .getOrDefault(resolvedCert)
            }
            if (assetUris.second == null && pk8File != null && (forceRescan || resolvedKey.isBlank())) {
                resolvedKey = runCatching { FileProvider.getUriForFile(appContext, authority, pk8File).toString() }
                    .getOrDefault(resolvedKey)
            }
        }

        val updated = settings.copy(
            carPlayLocalCertUri = resolvedCert,
            carPlayLocalKeyUri = resolvedKey
        )
        if (updated != settings && !forceRescan) {
            settingsStore.save(updated)
        }
        return updated
    }

    private fun importFromAssetsMfi(authority: String): Pair<String?, String?> {
        val entries = runCatching { appContext.assets.list("mfi").orEmpty() }.getOrDefault(emptyArray())
        val p7bName = entries.firstOrNull { it.endsWith(".p7b", ignoreCase = true) }
        val pk8Name = entries.firstOrNull { it.endsWith(".pk8", ignoreCase = true) }
        if (p7bName == null && pk8Name == null) return null to null

        val destDir = File(appContext.filesDir, "carplay").apply {
            if (!exists()) runCatching { mkdirs() }
        }
        fun extractAsset(name: String?): String? {
            if (name == null) return null
            return runCatching {
                val dest = File(destDir, name)
                appContext.assets.open("mfi/$name").use { input ->
                    dest.outputStream().use { output ->
                        input.copyTo(output)
                    }
                }
                FileProvider.getUriForFile(appContext, authority, dest).toString()
            }.getOrNull()
        }
        return extractAsset(p7bName) to extractAsset(pk8Name)
    }

    companion object {
        @Volatile private var instance: OpenDriveSessionCoordinator? = null

        fun get(context: Context): OpenDriveSessionCoordinator {
            return instance ?: synchronized(this) {
                instance ?: OpenDriveSessionCoordinator(context.applicationContext).also {
                    instance = it
                }
            }
        }
    }
}
