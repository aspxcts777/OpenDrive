package com.opendrive.session

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.bluetooth.BluetoothAdapter
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.hardware.usb.UsbDevice
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.provider.Settings
import android.view.MotionEvent
import android.view.Surface
import androidx.core.app.NotificationCompat
import androidx.core.content.FileProvider
import com.opendrive.BuildConfig
import com.opendrive.MainActivity
import com.opendrive.androidauto.AndroidAutoAdapterState
import com.opendrive.androidauto.AndroidAutoCoreStage
import com.opendrive.androidauto.AndroidAutoHotspotMode
import com.opendrive.androidauto.AndroidAutoKeyStore
import com.opendrive.androidauto.AndroidAutoSessionAdapter
import com.opendrive.androidauto.AndroidAutoTransportMode
import com.opendrive.audio.ConcertHallDspController
import com.opendrive.audio.EqualizerPreset
import com.opendrive.carplay.CarPlayAdapterState
import com.opendrive.carplay.CarPlayCoreStage
import com.opendrive.carplay.CarPlayHotspotMode
import com.opendrive.carplay.CarPlayMfiMode
import com.opendrive.carplay.CarPlaySessionAdapter
import com.opendrive.carplay.CarPlayTransportMode
import com.opendrive.nativebridge.NativeEngine
import com.opendrive.system.SystemPrerequisitesInspector
import com.opendrive.system.SystemPrerequisitesStatus
import com.opendrive.ui.projection.ProjectionMode
import com.opendrive.update.GitHubUpdateChecker
import com.opendrive.update.GitHubUpdateState
import com.opendrive.usb.DetectedUsbDevice
import com.opendrive.usb.DetectedUsbRole
import com.opendrive.usb.UsbManager
import com.opendrive.wireless.BluetoothManager
import com.opendrive.wireless.HeadunitHotspotController
import com.opendrive.wireless.PairedPhoneDevice
import com.opendrive.wireless.WifiDirectCapabilities
import com.opendrive.wireless.WifiDirectManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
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
    val pendingCarPlayVpnRequest: Int = 0,
    val wirelessTakingTooLong: Boolean = false,
    val wifiDirectFallbackNotice: String? = null,
    val showHotspotFallbackActions: Boolean = false,
    val pendingHotspotSettingsRedirect: Int = 0,
    val activeCarPlayTransport: CarPlayTransportMode? = null,
    val activeAaTransport: AndroidAutoTransportMode? = null,
    val prerequisites: SystemPrerequisitesStatus = SystemPrerequisitesStatus(),
    val updateState: GitHubUpdateState = GitHubUpdateState.Idle,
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

    private val nativeEngineLock = Any()
    @Volatile private var activeCarPlayTransport: CarPlayTransportMode? = null
    @Volatile private var activeAaTransport: AndroidAutoTransportMode? = null
    @Volatile private var activeWiredUsbDevice: UsbDevice? = null
    @Volatile private var activeSessionUsbDeviceId: Int? = null
    private var wirelessWaitJob: Job? = null
    private var wirelessWaitGeneration: Int = 0
    private var handledFallbackGeneration: Int = -1
    private var reconnectJob: Job? = null
    @Volatile private var reconnectAttempt: Int = 0
    @Volatile private var userStoppedSession: Boolean = false
    @Volatile private var aaExitedToHome: Boolean = false
    @Volatile private var aaExitedAtMs: Long = 0L
    @Volatile private var lastStartedMode: ProjectionMode? = null
    @Volatile private var lastCarPlayTransport: CarPlayTransportMode? = null
    @Volatile private var lastAaTransport: AndroidAutoTransportMode? = null

    private val bluetoothOnReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
            val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
            if (state != BluetoothAdapter.STATE_ON) return
            refreshHardwareInventory()
            if (userStoppedSession) return
            val active = _uiState.value.activeMode
            if (active == null && _uiState.value.settings.autoOpenPreviousDevice) {
                tryAutoOpenRememberedDeviceOnLaunch(appContext)
            } else if (active != null && !_uiState.value.isStreaming && _uiState.value.errorMessage != null) {
                scheduleBoundedReconnect(immediate = true)
            }
        }
    }

    private val carPlayAdapter: CarPlaySessionAdapter = CarPlaySessionAdapter(
        context = appContext,
        onOemHomeRequested = ::launchHeadunitHomeScreen,
        mediaPcmFilterFactory = ConcertHallDspController::createMediaPcmFilter
    ) { stage, detail, error ->
        synchronized(nativeEngineLock) {
            if (NativeEngine.isLoaded) {
                NativeEngine.updateCarPlayStage(stage, detail)
                if (stage == CarPlayCoreStage.STREAMING) {
                    NativeEngine.onConnectionSucceeded()
                } else if (stage == CarPlayCoreStage.FAILED && error != null) {
                    NativeEngine.onConnectionFailed(error)
                }
            }
        }
        if (stage == CarPlayCoreStage.FAILED && _uiState.value.activeMode == ProjectionMode.CARPLAY) {
            OpenDriveService.stop(appContext)
            if (!userStoppedSession && carPlayAdapter.state.value.retryableError) {
                scheduleBoundedReconnect()
            }
        }
        if (stage == CarPlayCoreStage.STREAMING) {
            reconnectAttempt = 0
            reconnectJob?.cancel()
        }
        if (stage == CarPlayCoreStage.STREAMING || stage == CarPlayCoreStage.FAILED || stage == CarPlayCoreStage.IDLE) {
            refreshTelemetry()
        }
    }

    private val androidAutoAdapter: AndroidAutoSessionAdapter = AndroidAutoSessionAdapter(
        context = appContext,
        onOemHomeRequested = ::handleAndroidAutoOemExit,
        mediaPcmFilterFactory = ConcertHallDspController::createMediaPcmFilter
    ) { stage, detail, error ->
        synchronized(nativeEngineLock) {
            if (NativeEngine.isLoaded) {
                NativeEngine.updateAndroidAutoStage(stage, detail)
                if (stage == AndroidAutoCoreStage.STREAMING) {
                    NativeEngine.onConnectionSucceeded()
                } else if (stage == AndroidAutoCoreStage.FAILED && error != null) {
                    NativeEngine.onConnectionFailed(error)
                }
            }
        }
        if (stage == AndroidAutoCoreStage.FAILED && _uiState.value.activeMode == ProjectionMode.ANDROID_AUTO) {
            OpenDriveService.stop(appContext)
            if (!userStoppedSession && isRetryableAaFailure(error)) {
                scheduleBoundedReconnect()
            }
        }
        if (stage == AndroidAutoCoreStage.STREAMING) {
            reconnectAttempt = 0
            reconnectJob?.cancel()
        }
        if (stage == AndroidAutoCoreStage.STREAMING || stage == AndroidAutoCoreStage.FAILED || stage == AndroidAutoCoreStage.IDLE) {
            refreshTelemetry()
        }
    }

    init {
        val engineReady = NativeEngine.safeInitialize()
        val version = if (engineReady) {
            runCatching { NativeEngine.getEngineVersion() }.getOrDefault("0.1.0")
        } else {
            "0.1.0"
        }
        val loadedSettings = autoImportCredentials(settingsStore.load())
        ConcertHallDspController.configureAll(
            enabled = loadedSettings.concertHallEnabled,
            intensity = loadedSettings.concertHallIntensity,
            preserveSubwoofer = loadedSettings.concertHallPreserveSubwoofer,
            subCutoffHz = loadedSettings.concertHallSubCutoffHz,
            equalizerPreset = loadedSettings.equalizerPreset,
            highPassCutoffHz = loadedSettings.dspHighPassHz,
            lowPassCutoffHz = loadedSettings.dspLowPassHz
        )
        val (screenW, screenH) = carPlayAdapter.detectNativeDisplaySize()
        val loadedOemIcon = loadOemBitmap(loadedSettings.oemIconPath)
        _uiState.update {
            it.copy(
                rustEngineReady = engineReady,
                rustEngineVersion = version,
                detectedScreenWidth = screenW,
                detectedScreenHeight = screenH,
                oemIconBitmap = loadedOemIcon,
                settings = loadedSettings
            )
        }
        refreshHardwareInventory()
        refreshTelemetry()
        checkForUpdates(manual = false)
        registerBluetoothStateListener()
        scope.launch(Dispatchers.IO) {
            runCatching {
                AndroidAutoKeyStore.loadKeyManager(
                    appContext,
                    loadedSettings.aaClientCertUri,
                    loadedSettings.aaClientKeyUri
                )
            }
        }

        scope.launch {
            carPlayAdapter.state.collect { cp ->
                if (cp.streaming && activeCarPlayTransport == CarPlayTransportMode.WIRED && activeSessionUsbDeviceId == null) {
                    activeSessionUsbDeviceId = usbManager.listDevices()
                        .firstOrNull { it.role == DetectedUsbRole.APPLE_IPHONE }
                        ?.device?.deviceId
                } else if (!cp.running && _uiState.value.activeMode == ProjectionMode.CARPLAY) {
                    activeSessionUsbDeviceId = null
                }
                if (cp.streaming && _uiState.value.activeMode == ProjectionMode.CARPLAY) {
                    rememberActiveSession(ProjectionMode.CARPLAY, cp.peerName)
                    wirelessWaitJob?.cancel()
                }
                val activeFallback = cp.wifiDirectFallbackRequired &&
                    _uiState.value.activeMode == ProjectionMode.CARPLAY &&
                    !cp.streaming
                val fallbackMsg = if (activeFallback) {
                    cp.wifiDirectFallbackMessage ?: HeadunitHotspotController.WIFI_DIRECT_FALLBACK_MESSAGE
                } else {
                    null
                }
                _uiState.update { cur ->
                    val active = cur.activeMode == ProjectionMode.CARPLAY
                    cur.copy(
                        carPlayState = cp,
                        connectionStatus = if (active) cp.statusText else cur.connectionStatus,
                        detailText = if (active) cp.detail.ifBlank { cp.hotspotSsid.orEmpty() } else cur.detailText,
                        isStreaming = if (active) cp.streaming else cur.isStreaming,
                        wirelessTakingTooLong = if (active && (cp.streaming || activeFallback)) false else cur.wirelessTakingTooLong,
                        wifiDirectFallbackNotice = if (active) fallbackMsg else cur.wifiDirectFallbackNotice,
                        showHotspotFallbackActions = if (active) activeFallback else cur.showHotspotFallbackActions,
                        errorMessage = if (active) cp.errorMessage else cur.errorMessage
                    )
                }
                if (activeFallback) {
                    handleWifiDirectFallbackTriggered(
                        fallbackMsg ?: HeadunitHotspotController.WIFI_DIRECT_FALLBACK_MESSAGE
                    )
                }
            }
        }

        scope.launch {
            androidAutoAdapter.state.collect { aa ->
                if (aa.streaming && activeAaTransport == AndroidAutoTransportMode.WIRED_USB && activeSessionUsbDeviceId == null) {
                    activeSessionUsbDeviceId = usbManager.listDevices()
                        .firstOrNull { it.role == DetectedUsbRole.ANDROID_PHONE }
                        ?.device?.deviceId
                } else if (!aa.running && _uiState.value.activeMode == ProjectionMode.ANDROID_AUTO) {
                    activeSessionUsbDeviceId = null
                }
                if (aa.streaming && _uiState.value.activeMode == ProjectionMode.ANDROID_AUTO) {
                    rememberActiveSession(ProjectionMode.ANDROID_AUTO, aa.detail)
                    wirelessWaitJob?.cancel()
                }
                val activeFallback = aa.wifiDirectFallbackRequired &&
                    _uiState.value.activeMode == ProjectionMode.ANDROID_AUTO &&
                    !aa.streaming
                val fallbackMsg = if (activeFallback) {
                    aa.wifiDirectFallbackMessage ?: HeadunitHotspotController.WIFI_DIRECT_FALLBACK_MESSAGE
                } else {
                    null
                }
                _uiState.update { cur ->
                    val active = cur.activeMode == ProjectionMode.ANDROID_AUTO
                    cur.copy(
                        androidAutoState = aa,
                        connectionStatus = if (active) aa.statusText else cur.connectionStatus,
                        detailText = if (active) aa.detail.ifBlank { aa.hotspotSsid.orEmpty() } else cur.detailText,
                        isStreaming = if (active) aa.streaming else cur.isStreaming,
                        wirelessTakingTooLong = if (active && (aa.streaming || activeFallback)) false else cur.wirelessTakingTooLong,
                        wifiDirectFallbackNotice = if (active) fallbackMsg else cur.wifiDirectFallbackNotice,
                        showHotspotFallbackActions = if (active) activeFallback else cur.showHotspotFallbackActions,
                        errorMessage = if (active) aa.errorMessage else cur.errorMessage
                    )
                }
                if (activeFallback) {
                    handleWifiDirectFallbackTriggered(
                        fallbackMsg ?: HeadunitHotspotController.WIFI_DIRECT_FALLBACK_MESSAGE
                    )
                }
            }
        }
    }

    fun updateSettings(updated: OpenDriveSettings) {
        val sanitized = updated.copy(concertHallIntensity = updated.concertHallIntensity.coerceIn(0f, 1f))
        ConcertHallDspController.configureAll(
            enabled = sanitized.concertHallEnabled,
            intensity = sanitized.concertHallIntensity,
            preserveSubwoofer = sanitized.concertHallPreserveSubwoofer,
            subCutoffHz = sanitized.concertHallSubCutoffHz,
            equalizerPreset = sanitized.equalizerPreset,
            highPassCutoffHz = sanitized.dspHighPassHz,
            lowPassCutoffHz = sanitized.dspLowPassHz
        )
        settingsStore.save(sanitized)
        _uiState.update { it.copy(settings = sanitized) }
    }

    fun updateConcertHall(enabled: Boolean, intensity: Float) {
        val clamped = intensity.coerceIn(0f, 1f)
        val cur = _uiState.value.settings
        ConcertHallDspController.configureAll(
            enabled = enabled,
            intensity = clamped,
            preserveSubwoofer = cur.concertHallPreserveSubwoofer,
            subCutoffHz = cur.concertHallSubCutoffHz,
            equalizerPreset = cur.equalizerPreset,
            highPassCutoffHz = cur.dspHighPassHz,
            lowPassCutoffHz = cur.dspLowPassHz
        )
        val updated = cur.copy(
            concertHallEnabled = enabled,
            concertHallIntensity = clamped
        )
        settingsStore.save(updated)
        _uiState.update { it.copy(settings = updated) }
    }

    fun updateAudioDsp(
        preserveSubwoofer: Boolean = _uiState.value.settings.concertHallPreserveSubwoofer,
        subCutoffHz: Int = _uiState.value.settings.concertHallSubCutoffHz,
        equalizerPreset: EqualizerPreset = _uiState.value.settings.equalizerPreset,
        highPassHz: Int = _uiState.value.settings.dspHighPassHz,
        lowPassHz: Int = _uiState.value.settings.dspLowPassHz
    ) {
        val clampedSubHz = subCutoffHz.coerceIn(10, 120)
        val cur = _uiState.value.settings
        ConcertHallDspController.configureAll(
            enabled = cur.concertHallEnabled,
            intensity = cur.concertHallIntensity,
            preserveSubwoofer = preserveSubwoofer,
            subCutoffHz = clampedSubHz,
            equalizerPreset = equalizerPreset,
            highPassCutoffHz = highPassHz,
            lowPassCutoffHz = lowPassHz
        )
        val updated = cur.copy(
            concertHallPreserveSubwoofer = preserveSubwoofer,
            concertHallSubCutoffHz = clampedSubHz,
            equalizerPreset = equalizerPreset,
            dspHighPassHz = highPassHz,
            dspLowPassHz = lowPassHz
        )
        settingsStore.save(updated)
        _uiState.update { it.copy(settings = updated) }
    }

    fun checkForUpdates(manual: Boolean = true) {
        scope.launch {
            if (manual) {
                _uiState.update { it.copy(updateState = GitHubUpdateState.Checking) }
            }
            val result = GitHubUpdateChecker.checkForUpdates(BuildConfig.VERSION_NAME)
            if (manual || result is GitHubUpdateState.UpdateAvailable) {
                _uiState.update { it.copy(updateState = result) }
            }
        }
    }

    fun getActiveCarPlayTransport(): CarPlayTransportMode? = activeCarPlayTransport

    fun getActiveAaTransport(): AndroidAutoTransportMode? = activeAaTransport

    fun launchHeadunitHomeScreen() {
        val homeIntent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_HOME)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        }
        runCatching { appContext.startActivity(homeIntent) }
    }

    private fun handleAndroidAutoOemExit() {
        scope.launch {
            aaExitedToHome = true
            aaExitedAtMs = android.os.SystemClock.elapsedRealtime()
            launchHeadunitHomeScreen()
        }
    }

    fun onUiResumed() {
        refreshHardwareInventory()
        if (aaExitedToHome &&
            !userStoppedSession &&
            _uiState.value.activeMode == ProjectionMode.ANDROID_AUTO &&
            android.os.SystemClock.elapsedRealtime() - aaExitedAtMs >= 500L
        ) {
            aaExitedToHome = false
            if (!_uiState.value.isStreaming && !_uiState.value.androidAutoState.running) {
                val transport = lastAaTransport ?: _uiState.value.settings.aaTransport
                val usbDev = if (transport == AndroidAutoTransportMode.WIRED_USB) activeWiredUsbDevice else null
                startAndroidAuto(transport, usbDev)
            }
        }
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
            ProjectionMode.ANDROID_AUTO -> {
                val targetTransport = updated.resolveReconnectAndroidAutoTransport(previous, activeAaTransport)
                val usbDev = if (targetTransport == AndroidAutoTransportMode.WIRED_USB) {
                    activeWiredUsbDevice
                } else {
                    null
                }
                startAndroidAuto(targetTransport, usbDev)
            }
            null -> Unit
        }
    }

    fun scanCarPlayCredentials(): String {
        val current = _uiState.value.settings
        val updated = autoImportCarPlayCredentials(current, forceRescan = true)
        if (updated.carPlayLocalCertUri.isNotBlank() && updated.carPlayLocalKeyUri.isNotBlank()) {
            val validation = carPlayAdapter.validateLocalCredentials(
                updated.carPlayLocalCertUri,
                updated.carPlayLocalKeyUri
            )
            return validation.fold(
                onSuccess = { major ->
                    updateSettings(updated)
                    _uiState.update { it.copy(errorMessage = null) }
                    "Loaded .p7b/.pk8 credentials (MFi AuthV$major)"
                },
                onFailure = { err ->
                    val msg = err.message ?: "Invalid CarPlay credentials"
                    _uiState.update { it.copy(errorMessage = msg) }
                    msg
                }
            )
        }
        return "Place .p7b & .pk8 in assets/mfi or ${preferredCredentialFolder("carplay").absolutePath}"
    }

    fun scanAndroidAutoCredentials(): String {
        val current = _uiState.value.settings
        val updated = autoImportAndroidAutoCredentials(current, forceRescan = true)
        if (updated.aaClientCertUri.isNotBlank() && updated.aaClientKeyUri.isNotBlank()) {
            val validation = AndroidAutoKeyStore.validateCredentials(
                appContext,
                updated.aaClientCertUri,
                updated.aaClientKeyUri
            )
            return validation.fold(
                onSuccess = {
                    updateSettings(updated)
                    _uiState.update { it.copy(errorMessage = null) }
                    "Loaded & verified Android Auto TLS cert & key"
                },
                onFailure = { err ->
                    val msg = err.message ?: "Invalid Android Auto cert/key pair"
                    _uiState.update { it.copy(errorMessage = msg) }
                    msg
                }
            )
        }
        return "Place AA cert & key in assets/aa or ${preferredCredentialFolder("aa").absolutePath}"
    }

    fun reportPickerUnavailable(kind: String) {
        _uiState.update {
            it.copy(errorMessage = "No system file picker available for $kind.")
        }
    }

    fun reportError(message: String) {
        _uiState.update { it.copy(errorMessage = message) }
    }

    fun requiresCarPlayVpnConsent(transportOverride: CarPlayTransportMode? = null): Boolean {
        val transport = transportOverride ?: _uiState.value.settings.carPlayTransport
        return transport == CarPlayTransportMode.WIRED && VpnService.prepare(appContext) != null
    }

    fun consumePendingCarPlayVpnRequest() {
        _uiState.update { it.copy(pendingCarPlayVpnRequest = 0) }
    }

    fun consumePendingHotspotSettingsRedirect() {
        _uiState.update { it.copy(pendingHotspotSettingsRedirect = 0) }
    }

    fun triggerManualHotspotFallback() {
        when (_uiState.value.activeMode) {
            ProjectionMode.ANDROID_AUTO -> {
                if (activeAaTransport == AndroidAutoTransportMode.WIRELESS_NATIVE) {
                    androidAutoAdapter.switchToHotspotFallback()
                }
            }
            ProjectionMode.CARPLAY -> {
                if (activeCarPlayTransport == CarPlayTransportMode.WIRELESS) {
                    carPlayAdapter.switchToHotspotFallback()
                }
            }
            null -> Unit
        }
    }

    private fun startWirelessWaitTimers(isWifiDirectMode: Boolean) {
        wirelessWaitJob?.cancel()
        val gen = ++wirelessWaitGeneration
        handledFallbackGeneration = -1
        _uiState.update {
            it.copy(
                wirelessTakingTooLong = false,
                wifiDirectFallbackNotice = null,
                showHotspotFallbackActions = false,
                pendingHotspotSettingsRedirect = 0
            )
        }
        wirelessWaitJob = scope.launch {
            delay(WIRELESS_TAKING_TIME_MS)
            if (gen != wirelessWaitGeneration) return@launch
            val state = _uiState.value
            if (state.activeMode != null && !state.isStreaming && state.wifiDirectFallbackNotice == null) {
                _uiState.update { it.copy(wirelessTakingTooLong = true) }
            }
            if (!isWifiDirectMode) return@launch

            delay(WIRELESS_AUTO_FALLBACK_DELAY_MS - WIRELESS_TAKING_TIME_MS)
            if (gen != wirelessWaitGeneration) return@launch
            val afterWait = _uiState.value
            val inActiveHandshake = when (afterWait.activeMode) {
                ProjectionMode.CARPLAY -> afterWait.carPlayState.stageCode in setOf(
                    CarPlayCoreStage.HANDSHAKING_IAP2,
                    CarPlayCoreStage.HANDSHAKING_AIRPLAY,
                    CarPlayCoreStage.STREAMING
                )
                ProjectionMode.ANDROID_AUTO -> afterWait.androidAutoState.stageCode in setOf(
                    AndroidAutoCoreStage.VERSION_NEGOTIATION,
                    AndroidAutoCoreStage.TLS_HANDSHAKE,
                    AndroidAutoCoreStage.SERVICE_DISCOVERY,
                    AndroidAutoCoreStage.CHANNEL_SETUP,
                    AndroidAutoCoreStage.STREAMING
                )
                null -> true
            }
            if (afterWait.activeMode != null &&
                !afterWait.isStreaming &&
                afterWait.wifiDirectFallbackNotice == null &&
                !inActiveHandshake
            ) {
                triggerManualHotspotFallback()
            }
        }
    }

    private fun clearWirelessWaitTimers() {
        wirelessWaitJob?.cancel()
        wirelessWaitJob = null
        wirelessWaitGeneration += 1
        handledFallbackGeneration = -1
        _uiState.update {
            it.copy(
                wirelessTakingTooLong = false,
                wifiDirectFallbackNotice = null,
                showHotspotFallbackActions = false,
                pendingHotspotSettingsRedirect = 0
            )
        }
    }

    private fun handleWifiDirectFallbackTriggered(message: String) {
        val gen = wirelessWaitGeneration
        if (handledFallbackGeneration == gen) return
        handledFallbackGeneration = gen
        wirelessWaitJob?.cancel()
        scope.launch {
            val enabled = withContext(Dispatchers.IO) {
                HeadunitHotspotController.tryEnableSystemHotspot(appContext)
            }
            if (gen != wirelessWaitGeneration) return@launch
            if (enabled) {
                _uiState.update {
                    it.copy(
                        wirelessTakingTooLong = false,
                        wifiDirectFallbackNotice = "$message · Headunit Hotspot enabled",
                        showHotspotFallbackActions = true
                    )
                }
            } else {
                _uiState.update { cur ->
                    cur.copy(
                        wirelessTakingTooLong = false,
                        wifiDirectFallbackNotice = message,
                        showHotspotFallbackActions = true,
                        pendingHotspotSettingsRedirect = cur.pendingHotspotSettingsRedirect + 1
                    )
                }
            }
        }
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
                _uiState.update {
                    it.copy(
                        settings = updated,
                        oemIconBitmap = bitmap
                    )
                }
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
        _uiState.update {
            it.copy(
                settings = updated,
                oemIconBitmap = null
            )
        }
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
        val prereqs = SystemPrerequisitesInspector.inspect(appContext, usb)
        _uiState.update {
            it.copy(
                usbDevices = usb,
                bondedPhones = bt,
                wifiCapabilities = wifi,
                prerequisites = prereqs
            )
        }
    }

    fun startCarPlay(transportOverride: CarPlayTransportMode? = null, usbDevice: UsbDevice? = null) {
        reconnectJob?.cancel()
        userStoppedSession = false
        aaExitedToHome = false
        androidAutoAdapter.stop()
        val settings = _uiState.value.settings
        val transport = transportOverride ?: settings.carPlayTransport
        lastStartedMode = ProjectionMode.CARPLAY
        lastCarPlayTransport = transport
        val config = settings.toCarPlayConfig(transport)
        activeCarPlayTransport = transport
        activeAaTransport = null
        activeWiredUsbDevice = if (transport == CarPlayTransportMode.WIRED) usbDevice else null
        activeSessionUsbDeviceId = activeWiredUsbDevice?.deviceId
        if (config.mfiMode == CarPlayMfiMode.LOCAL_FILES && !config.hasLocalPkcsCredentials()) {
            val msg = "Missing CarPlay .p7b certificate or .pk8 private key"
            _uiState.update {
                it.copy(
                    activeMode = ProjectionMode.CARPLAY,
                    activeTransportLabel = if (transport == CarPlayTransportMode.WIRELESS) "Wireless" else "Wired USB",
                    connectionStatus = "CarPlay Credentials Missing",
                    detailText = msg,
                    isStreaming = false,
                    errorMessage = msg
                )
            }
            return
        }
        val transportCode = if (transport == CarPlayTransportMode.WIRELESS) {
            NativeEngine.TRANSPORT_WIFI_DIRECT
        } else {
            NativeEngine.TRANSPORT_USB
        }
        synchronized(nativeEngineLock) {
            if (NativeEngine.isLoaded) {
                NativeEngine.disconnect()
                NativeEngine.onDeviceDetected(NativeEngine.DEVICE_IOS, transportCode)
                NativeEngine.startConnection()
            }
        }
        _uiState.update {
            it.copy(
                activeMode = ProjectionMode.CARPLAY,
                activeCarPlayTransport = transport,
                activeAaTransport = null,
                activeTransportLabel = transport.displayLabel,
                connectionStatus = "Starting Apple CarPlay...",
                detailText = "Credentials: .p7b + .pk8",
                isStreaming = false,
                errorMessage = null
            )
        }
        if (transport == CarPlayTransportMode.WIRELESS) {
            startWirelessWaitTimers(isWifiDirectMode = config.hotspotMode == CarPlayHotspotMode.WIFI_P2P)
        } else {
            clearWirelessWaitTimers()
        }
        val result = carPlayAdapter.start(config) {
            androidAutoAdapter.awaitStopped(3_500L)
        }
        if (result.isSuccess) {
            OpenDriveService.start(appContext, "Apple CarPlay (${transport.displayLabel})")
        } else {
            val msg = result.exceptionOrNull()?.message ?: "Failed to start Apple CarPlay"
            _uiState.update {
                it.copy(
                    connectionStatus = "CarPlay Failed",
                    detailText = msg,
                    isStreaming = false,
                    errorMessage = msg
                )
            }
        }
        refreshTelemetry()
    }

    fun startAndroidAuto(
        transportOverride: AndroidAutoTransportMode? = null,
        usbDevice: UsbDevice? = null
    ) {
        reconnectJob?.cancel()
        userStoppedSession = false
        aaExitedToHome = false
        carPlayAdapter.stop()
        val settings = _uiState.value.settings
        val transport = transportOverride ?: settings.aaTransport
        lastStartedMode = ProjectionMode.ANDROID_AUTO
        lastAaTransport = transport
        val config = settings.toAndroidAutoConfig(transport)
        activeAaTransport = transport
        activeCarPlayTransport = null
        activeWiredUsbDevice = if (transport == AndroidAutoTransportMode.WIRED_USB) usbDevice else null
        activeSessionUsbDeviceId = activeWiredUsbDevice?.deviceId
        val transportCode = when (transport) {
            AndroidAutoTransportMode.WIRED_USB -> NativeEngine.TRANSPORT_USB
            AndroidAutoTransportMode.WIRELESS_NATIVE -> NativeEngine.TRANSPORT_WIFI_DIRECT
            AndroidAutoTransportMode.HEADUNIT_SERVER_TCP -> NativeEngine.TRANSPORT_WIFI_TCP
        }
        synchronized(nativeEngineLock) {
            if (NativeEngine.isLoaded) {
                NativeEngine.disconnect()
                NativeEngine.onDeviceDetected(NativeEngine.DEVICE_ANDROID, transportCode)
                NativeEngine.startConnection()
            }
        }
        val label = transport.displayLabel
        _uiState.update {
            it.copy(
                activeMode = ProjectionMode.ANDROID_AUTO,
                activeAaTransport = transport,
                activeCarPlayTransport = null,
                activeTransportLabel = label,
                connectionStatus = "Starting Android Auto...",
                detailText = label,
                isStreaming = false,
                errorMessage = null
            )
        }
        if (transport == AndroidAutoTransportMode.WIRELESS_NATIVE) {
            startWirelessWaitTimers(isWifiDirectMode = config.hotspotMode == AndroidAutoHotspotMode.WIFI_P2P)
        } else {
            clearWirelessWaitTimers()
        }
        val result = androidAutoAdapter.start(config, usbDevice) {
            carPlayAdapter.awaitStopped(3_500L)
        }
        if (result.isSuccess) {
            OpenDriveService.start(appContext, "Android Auto ($label)")
        } else {
            val msg = result.exceptionOrNull()?.message ?: "Failed to start Android Auto"
            _uiState.update {
                it.copy(
                    connectionStatus = "Android Auto Failed",
                    detailText = msg,
                    isStreaming = false,
                    errorMessage = msg
                )
            }
        }
        refreshTelemetry()
    }

    fun stopActiveSession() {
        userStoppedSession = true
        aaExitedToHome = false
        reconnectJob?.cancel()
        reconnectAttempt = 0
        clearWirelessWaitTimers()
        activeCarPlayTransport = null
        activeAaTransport = null
        activeWiredUsbDevice = null
        activeSessionUsbDeviceId = null
        carPlayAdapter.stop()
        androidAutoAdapter.stop()
        synchronized(nativeEngineLock) {
            if (NativeEngine.isLoaded) {
                NativeEngine.disconnect()
            }
        }
        OpenDriveService.stop(appContext)
        _uiState.update {
            it.copy(
                activeMode = null,
                activeCarPlayTransport = null,
                activeAaTransport = null,
                activeTransportLabel = "",
                connectionStatus = "Disconnected",
                detailText = "Connect an iPhone or Android device via USB or start Wireless mode.",
                isStreaming = false,
                errorMessage = null
            )
        }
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
                val targetTransport = activeAaTransport ?: _uiState.value.settings.aaTransport
                val usbDev = if (targetTransport == AndroidAutoTransportMode.WIRED_USB) {
                    activeWiredUsbDevice
                } else {
                    null
                }
                startAndroidAuto(targetTransport, usbDev)
            }
            null -> Unit
        }
    }

    fun handleUsbAttached(device: UsbDevice) {
        refreshHardwareInventory()
        val role = usbManager.classifyDevice(device)
        if (role == DetectedUsbRole.UNKNOWN) return
        if (!usbManager.hasPermission(device)) {
            val activeMode = _uiState.value.activeMode
            val shouldRequest = _uiState.value.settings.autoConnectUsb ||
                (role == DetectedUsbRole.MFI_CH341_BRIDGE && activeMode == ProjectionMode.CARPLAY) ||
                (role == DetectedUsbRole.ANDROID_PHONE && activeMode == ProjectionMode.ANDROID_AUTO &&
                    activeAaTransport == AndroidAutoTransportMode.WIRED_USB) ||
                (role == DetectedUsbRole.APPLE_IPHONE && activeMode == ProjectionMode.CARPLAY &&
                    activeCarPlayTransport == CarPlayTransportMode.WIRED)
            if (shouldRequest) {
                usbManager.requestPermission(device)
            }
            return
        }
        handlePermittedUsbDevice(device, role)
    }

    fun handleUsbPermissionResult(device: UsbDevice, granted: Boolean) {
        usbManager.clearPermissionCooldown(device.deviceId)
        androidAutoAdapter.notifyUsbPermissionResult(device.deviceId)
        refreshHardwareInventory()
        if (!granted) return
        handlePermittedUsbDevice(device, usbManager.classifyDevice(device))
    }

    fun handleUsbDetached(device: UsbDevice) {
        usbManager.clearPermissionCooldown(device.deviceId)
        androidAutoAdapter.notifyUsbDetached(device.deviceId)
        refreshHardwareInventory()
        val wasTrackedDevice = activeWiredUsbDevice?.deviceId == device.deviceId ||
            activeSessionUsbDeviceId == device.deviceId
        if (activeWiredUsbDevice?.deviceId == device.deviceId) {
            activeWiredUsbDevice = null
        }
        val role = usbManager.classifyDevice(device)
        synchronized(nativeEngineLock) {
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
        }
        val cur = _uiState.value
        val activeWiredPhoneRemoved = cur.activeMode == ProjectionMode.ANDROID_AUTO &&
            activeAaTransport == AndroidAutoTransportMode.WIRED_USB &&
            role == DetectedUsbRole.ANDROID_PHONE &&
            !cur.isStreaming &&
            cur.androidAutoState.stageCode != AndroidAutoCoreStage.USB_AOA_SWITCHING
        val activeWiredIphoneRemoved = cur.activeMode == ProjectionMode.CARPLAY &&
            activeCarPlayTransport == CarPlayTransportMode.WIRED &&
            role == DetectedUsbRole.APPLE_IPHONE &&
            !cur.isStreaming
        if ((cur.isStreaming && wasTrackedDevice) || activeWiredPhoneRemoved || activeWiredIphoneRemoved) {
            stopActiveSession()
            return
        }
        refreshTelemetry()
    }

    fun handleLaunchIntent(intent: Intent?) {
        if (intent == null) return
        when (intent.action) {
            android.hardware.usb.UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                val device = androidx.core.content.IntentCompat.getParcelableExtra(
                    intent,
                    android.hardware.usb.UsbManager.EXTRA_DEVICE,
                    UsbDevice::class.java
                )
                if (device != null) {
                    handleUsbAttached(device)
                }
            }
            android.hardware.usb.UsbManager.ACTION_USB_ACCESSORY_ATTACHED -> {
                refreshHardwareInventory()
                if (_uiState.value.settings.autoConnectUsb && _uiState.value.activeMode == null) {
                    val aaDev = usbManager.listDevices().firstOrNull {
                        it.role == DetectedUsbRole.ANDROID_PHONE && it.hasPermission
                    }?.device
                    startAndroidAuto(AndroidAutoTransportMode.WIRED_USB, aaDev)
                }
            }
        }
    }

    private fun handlePermittedUsbDevice(device: UsbDevice, role: DetectedUsbRole) {
        if (role == DetectedUsbRole.MFI_CH341_BRIDGE) {
            if (_uiState.value.activeMode == ProjectionMode.CARPLAY) {
                carPlayAdapter.reconnectMfi()
            }
            return
        }
        if (!_uiState.value.settings.autoConnectUsb) return
        if (_uiState.value.activeMode != null) return
        when (role) {
            DetectedUsbRole.APPLE_IPHONE -> {
                if (requiresCarPlayVpnConsent(CarPlayTransportMode.WIRED)) {
                    activeWiredUsbDevice = device
                    _uiState.update {
                        it.copy(pendingCarPlayVpnRequest = it.pendingCarPlayVpnRequest + 1)
                    }
                } else {
                    startCarPlay(CarPlayTransportMode.WIRED, device)
                }
            }
            DetectedUsbRole.ANDROID_PHONE -> startAndroidAuto(AndroidAutoTransportMode.WIRED_USB, device)
            DetectedUsbRole.MFI_CH341_BRIDGE,
            DetectedUsbRole.UNKNOWN -> Unit
        }
    }

    fun getPendingWiredUsbDevice(): UsbDevice? = activeWiredUsbDevice

    fun handleBluetoothDeviceConnected(launchContext: Context, btAddress: String) {
        if (!_uiState.value.settings.autoOpenPreviousDevice) return
        if (_uiState.value.activeMode != null) return
        val remembered = settingsStore.getRememberedBtConnection(btAddress) ?: return
        val (modeName, transportName) = remembered
        when (modeName) {
            ProjectionMode.CARPLAY.name -> {
                if (!_uiState.value.settings.hasCarPlayAuthConfigured()) return
                val mode = CarPlayTransportMode.entries.firstOrNull { it.name == transportName }
                    ?: CarPlayTransportMode.WIRELESS
                if (mode == CarPlayTransportMode.WIRELESS) {
                    bringMainActivityToFront(launchContext)
                    startCarPlay(CarPlayTransportMode.WIRELESS)
                }
            }
            ProjectionMode.ANDROID_AUTO.name -> {
                val mode = AndroidAutoTransportMode.entries.firstOrNull { it.name == transportName }
                    ?: AndroidAutoTransportMode.WIRELESS_NATIVE
                if (mode == AndroidAutoTransportMode.WIRELESS_NATIVE) {
                    bringMainActivityToFront(launchContext)
                    startAndroidAuto(AndroidAutoTransportMode.WIRELESS_NATIVE)
                }
            }
        }
    }

    fun tryAutoOpenRememberedDeviceOnLaunch(context: Context) {
        if (!_uiState.value.settings.autoOpenPreviousDevice) return
        if (_uiState.value.activeMode != null) return

        // 1. Check already-attached & permitted USB devices matching remembered signature or autoConnectUsb
        val usbList = usbManager.listDevices()
        val lastConn = settingsStore.getLastRememberedConnection()
        val lastUsbSig = lastConn?.third.orEmpty()
        val permittedUsb = usbList.filter {
            it.hasPermission && (it.role == DetectedUsbRole.APPLE_IPHONE || it.role == DetectedUsbRole.ANDROID_PHONE)
        }
        val matchingUsb = permittedUsb.firstOrNull { usbSignature(it.device) == lastUsbSig }
            ?: if (_uiState.value.settings.autoConnectUsb) permittedUsb.firstOrNull() else null
        if (matchingUsb != null) {
            handlePermittedUsbDevice(matchingUsb.device, matchingUsb.role)
            return
        }

        // 2. Check currently connected Bluetooth A2DP / Headset phones matching remembered device
        bluetoothManager.queryConnectedBondedAddresses { connectedAddrs ->
            if (connectedAddrs.isEmpty() || _uiState.value.activeMode != null) return@queryConnectedBondedAddresses
            for (addr in connectedAddrs) {
                val remembered = settingsStore.getRememberedBtConnection(addr) ?: continue
                handleBluetoothDeviceConnected(context, addr)
                break
            }
        }
    }

    private fun rememberActiveSession(mode: ProjectionMode, peerName: String?) {
        val bonded = _uiState.value.bondedPhones
        val usbSig = activeWiredUsbDevice?.let(::usbSignature)
        val matchedBt = when (mode) {
            ProjectionMode.CARPLAY -> {
                if (activeCarPlayTransport == CarPlayTransportMode.WIRELESS) {
                    bonded.firstOrNull { !peerName.isNullOrBlank() && it.name.contains(peerName, ignoreCase = true) }?.address
                        ?: settingsStore.getLastBtAddress().takeIf { it.isNotBlank() }
                        ?: bonded.singleOrNull()?.address
                } else {
                    null
                }
            }
            ProjectionMode.ANDROID_AUTO -> {
                if (activeAaTransport == AndroidAutoTransportMode.WIRELESS_NATIVE) {
                    _uiState.value.settings.aaTargetBluetoothMac.trim().takeIf { it.isNotBlank() }
                        ?: bonded.firstOrNull { !peerName.isNullOrBlank() && it.name.contains(peerName, ignoreCase = true) }?.address
                        ?: settingsStore.getLastBtAddress().takeIf { it.isNotBlank() }
                        ?: bonded.singleOrNull()?.address
                } else {
                    null
                }
            }
        }
        val transportName = when (mode) {
            ProjectionMode.CARPLAY -> (activeCarPlayTransport ?: _uiState.value.settings.carPlayTransport).name
            ProjectionMode.ANDROID_AUTO -> (activeAaTransport ?: _uiState.value.settings.aaTransport).name
        }
        settingsStore.recordRememberedConnection(
            modeName = mode.name,
            transportName = transportName,
            btAddress = matchedBt,
            usbSignature = usbSig
        )
    }

    private fun usbSignature(device: UsbDevice): String =
        "${device.vendorId}:${device.productId}:${device.productName.orEmpty()}"

    private fun bringMainActivityToFront(context: Context) {
        val appCtx = context.applicationContext
        val intent = Intent(appCtx, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || Settings.canDrawOverlays(appCtx)) {
            runCatching { appCtx.startActivity(intent) }
            return
        }
        // On Android 10+ without SYSTEM_ALERT_WINDOW, post a BAL-safe FullScreenIntent notification
        val startedDirect = runCatching {
            appCtx.startActivity(intent)
            true
        }.getOrDefault(false)
        if (!startedDirect) {
            postWakeNotification(appCtx, intent)
        }
    }

    private fun postWakeNotification(context: Context, launchIntent: Intent) {
        val mgr = context.getSystemService(NotificationManager::class.java) ?: return
        val channelId = "opendrive_wake"
        val channel = NotificationChannel(
            channelId,
            "OpenDrive Auto-Connect",
            NotificationManager.IMPORTANCE_HIGH
        )
        mgr.createNotificationChannel(channel)
        val pi = PendingIntent.getActivity(
            context,
            2002,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notif = NotificationCompat.Builder(context, channelId)
            .setContentTitle("OpenDrive")
            .setContentText("Device connected — tap to open projection")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentIntent(pi)
            .setFullScreenIntent(pi, true)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .build()
        runCatching { mgr.notify(2002, notif) }
    }

    private fun registerBluetoothStateListener() {
        val filter = IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED)
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                appContext.registerReceiver(bluetoothOnReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                appContext.registerReceiver(bluetoothOnReceiver, filter)
            }
        }
    }

    private fun isRetryableAaFailure(error: String?): Boolean {
        if (error.isNullOrBlank()) return true
        val lower = error.lowercase()
        if (lower.contains("missing") || lower.contains("not configured") || lower.contains("certificate")) {
            return false
        }
        return true
    }

    private fun scheduleBoundedReconnect(immediate: Boolean = false) {
        if (userStoppedSession) return
        val mode = lastStartedMode ?: return
        if (!immediate && reconnectAttempt >= MAX_RECONNECT_ATTEMPTS) return
        reconnectJob?.cancel()
        val attempt = if (immediate) 0 else reconnectAttempt++
        val delayMs = if (immediate) 500L else (BASE_RECONNECT_DELAY_MS * (1L shl attempt))
        reconnectJob = scope.launch {
            delay(delayMs)
            if (userStoppedSession || _uiState.value.isStreaming) return@launch
            when (mode) {
                ProjectionMode.CARPLAY -> {
                    val t = lastCarPlayTransport ?: _uiState.value.settings.carPlayTransport
                    if (t == CarPlayTransportMode.WIRELESS) startCarPlay(t)
                }
                ProjectionMode.ANDROID_AUTO -> {
                    val t = lastAaTransport ?: _uiState.value.settings.aaTransport
                    if (t == AndroidAutoTransportMode.WIRELESS_NATIVE) startAndroidAuto(t)
                }
            }
        }
    }

    fun onSystemWakeFromSleep(context: Context) {
        if (userStoppedSession) return
        val active = _uiState.value.activeMode
        if (active != null && !_uiState.value.isStreaming) {
            scheduleBoundedReconnect(immediate = true)
        } else if (active == null && _uiState.value.settings.autoOpenPreviousDevice) {
            tryAutoOpenRememberedDeviceOnLaunch(context.applicationContext)
        }
    }

    fun onLinkLossShutdown() {
        if (_uiState.value.activeMode != null) {
            stopActiveSession()
        }
    }

    fun onWifiRadioDisabled() {
        // Leave wired USB sessions untouched; log/tear down wireless station dependencies gracefully
        val active = _uiState.value.activeMode ?: return
        val isWireless = when (active) {
            ProjectionMode.CARPLAY -> activeCarPlayTransport == CarPlayTransportMode.WIRELESS
            ProjectionMode.ANDROID_AUTO -> activeAaTransport == AndroidAutoTransportMode.WIRELESS_NATIVE
        }
        if (isWireless && !_uiState.value.isStreaming) {
            OpenDriveService.stop(appContext)
        }
    }

    fun onWifiRadioEnabled(context: Context) {
        if (userStoppedSession) return
        if (_uiState.value.activeMode != null && !_uiState.value.isStreaming) {
            scheduleBoundedReconnect(immediate = true)
        } else if (_uiState.value.activeMode == null && _uiState.value.settings.autoOpenPreviousDevice) {
            tryAutoOpenRememberedDeviceOnLaunch(context.applicationContext)
        }
    }

    private fun refreshTelemetry() {
        val snapshot = synchronized(nativeEngineLock) {
            if (NativeEngine.isLoaded) {
                runCatching { NativeEngine.getProtocolTelemetrySnapshot() }.getOrDefault("")
            } else {
                ""
            }
        }
        _uiState.update { it.copy(rustTelemetry = snapshot) }
    }

    private fun preferredCredentialFolder(dirName: String): File {
        val dir = appContext.getExternalFilesDir(dirName) ?: File(appContext.filesDir, dirName)
        if (!dir.exists()) {
            runCatching { dir.mkdirs() }
        }
        return dir
    }

    private fun autoImportCredentials(
        settings: OpenDriveSettings,
        forceRescan: Boolean = false
    ): OpenDriveSettings {
        val withCarPlay = autoImportCarPlayCredentials(settings, forceRescan)
        return autoImportAndroidAutoCredentials(withCarPlay, forceRescan)
    }

    private fun autoImportCarPlayCredentials(
        settings: OpenDriveSettings,
        forceRescan: Boolean
    ): OpenDriveSettings {
        val (resolvedCert, resolvedKey) = resolveCredentialPair(
            currentCertUri = settings.carPlayLocalCertUri,
            currentKeyUri = settings.carPlayLocalKeyUri,
            assetFolder = "mfi",
            internalDirName = "carplay",
            internalUriMarker = "/carplay_internal/",
            externalFolders = listOf("mfi", "carplay"),
            forceRescan = forceRescan,
            classifyEntry = { name, _ ->
                when {
                    name.endsWith(".p7b", ignoreCase = true) -> CredentialRole.CERT
                    name.endsWith(".pk8", ignoreCase = true) -> CredentialRole.KEY
                    else -> null
                }
            }
        )
        val updated = settings.copy(
            carPlayLocalCertUri = resolvedCert,
            carPlayLocalKeyUri = resolvedKey
        )
        if (updated != settings && !forceRescan) {
            settingsStore.save(updated)
        }
        return updated
    }

    private fun autoImportAndroidAutoCredentials(
        settings: OpenDriveSettings,
        forceRescan: Boolean
    ): OpenDriveSettings {
        val (resolvedCert, resolvedKey) = resolveCredentialPair(
            currentCertUri = settings.aaClientCertUri,
            currentKeyUri = settings.aaClientKeyUri,
            assetFolder = "aa",
            internalDirName = "aa",
            internalUriMarker = "/aa_internal/",
            externalFolders = listOf("aa"),
            forceRescan = forceRescan,
            classifyEntry = ::classifyAndroidAutoCredential
        )
        val updated = settings.copy(
            aaClientCertUri = resolvedCert,
            aaClientKeyUri = resolvedKey
        )
        if (updated != settings && !forceRescan) {
            settingsStore.save(updated)
        }
        return updated
    }

    private enum class CredentialRole { CERT, KEY }

    private fun classifyAndroidAutoCredential(name: String, headerBytes: () -> ByteArray?): CredentialRole? {
        val lower = name.lowercase()
        val ext = lower.substringAfterLast('.', "")
        if (ext !in setOf("pem", "crt", "cer", "p7b", "der", "key", "pk8")) return null
        if (ext in setOf("crt", "cer", "p7b")) return CredentialRole.CERT
        if (ext in setOf("key", "pk8")) return CredentialRole.KEY

        val header = headerBytes()?.let { String(it, Charsets.UTF_8) }.orEmpty()
        if (header.contains("BEGIN CERTIFICATE")) return CredentialRole.CERT
        if (header.contains("PRIVATE KEY")) return CredentialRole.KEY

        return when {
            lower.contains("key") || lower.contains("priv") || lower.contains("identity") -> CredentialRole.KEY
            lower.contains("cert") || lower.contains("chain") || lower.contains("ca") -> CredentialRole.CERT
            else -> null
        }
    }

    private fun resolveCredentialPair(
        currentCertUri: String,
        currentKeyUri: String,
        assetFolder: String,
        internalDirName: String,
        internalUriMarker: String,
        externalFolders: List<String>,
        forceRescan: Boolean,
        classifyEntry: (name: String, headerBytes: () -> ByteArray?) -> CredentialRole?
    ): Pair<String, String> {
        val authority = "${appContext.packageName}.fileprovider"
        val assetUris = importFromAssetsFolder(authority, assetFolder, internalDirName, classifyEntry)
        val usingAssetManagedCert = currentCertUri.isBlank() || currentCertUri.contains(internalUriMarker)
        val usingAssetManagedKey = currentKeyUri.isBlank() || currentKeyUri.contains(internalUriMarker)

        var resolvedCert = currentCertUri
        var resolvedKey = currentKeyUri

        if (assetUris.first != null && assetUris.second != null) {
            if (forceRescan || usingAssetManagedCert) {
                resolvedCert = assetUris.first!!
            }
            if (forceRescan || usingAssetManagedKey) {
                resolvedKey = assetUris.second!!
            }
        } else {
            if (usingAssetManagedCert) resolvedCert = ""
            if (usingAssetManagedKey) resolvedKey = ""
        }

        if (resolvedCert.isBlank() || resolvedKey.isBlank() || forceRescan) {
            val candidates = externalFolders.flatMap { folder ->
                listOfNotNull(appContext.getExternalFilesDir(folder), File(appContext.filesDir, folder))
            }.distinct()
            var certFile: File? = null
            var keyFile: File? = null
            for (dir in candidates) {
                for (file in dir.listFiles().orEmpty()) {
                    if (!file.isFile) continue
                    when (classifyEntry(file.name) { runCatching { file.inputStream().use(::readHeaderBytes) }.getOrNull() }) {
                        CredentialRole.CERT -> if (certFile == null) certFile = file
                        CredentialRole.KEY -> if (keyFile == null) keyFile = file
                        null -> Unit
                    }
                }
            }
            if (certFile != null && keyFile != null && (forceRescan || (resolvedCert.isBlank() && resolvedKey.isBlank()))) {
                resolvedCert = runCatching { FileProvider.getUriForFile(appContext, authority, certFile).toString() }
                    .getOrDefault(resolvedCert)
                resolvedKey = runCatching { FileProvider.getUriForFile(appContext, authority, keyFile).toString() }
                    .getOrDefault(resolvedKey)
            }
        }
        return resolvedCert to resolvedKey
    }

    private fun importFromAssetsFolder(
        authority: String,
        assetFolder: String,
        internalDirName: String,
        classifyEntry: (name: String, headerBytes: () -> ByteArray?) -> CredentialRole?
    ): Pair<String?, String?> {
        val entries = runCatching { appContext.assets.list(assetFolder).orEmpty() }.getOrDefault(emptyArray())
        var certName: String? = null
        var keyName: String? = null
        for (name in entries) {
            val role = classifyEntry(name) {
                runCatching {
                    appContext.assets.open("$assetFolder/$name").use(::readHeaderBytes)
                }.getOrNull()
            }
            when (role) {
                CredentialRole.CERT -> if (certName == null) certName = name
                CredentialRole.KEY -> if (keyName == null) keyName = name
                null -> Unit
            }
        }
        val destDir = File(appContext.filesDir, "$internalDirName/bundled")
        if (certName == null || keyName == null) {
            runCatching { destDir.deleteRecursively() }
            return null to null
        }

        if (!destDir.exists()) {
            runCatching { destDir.mkdirs() }
        }
        fun extractAsset(name: String?): String? {
            if (name == null) return null
            return runCatching {
                val dest = File(destDir, name)
                appContext.assets.open("$assetFolder/$name").use { input ->
                    dest.outputStream().use { output ->
                        input.copyTo(output)
                    }
                }
                FileProvider.getUriForFile(appContext, authority, dest).toString()
            }.getOrNull()
        }
        return extractAsset(certName) to extractAsset(keyName)
    }

    private fun readHeaderBytes(input: java.io.InputStream): ByteArray? {
        val buf = ByteArray(2048)
        var offset = 0
        while (offset < buf.size) {
            val count = input.read(buf, offset, buf.size - offset)
            if (count <= 0) break
            offset += count
        }
        return if (offset > 0) buf.copyOf(offset) else null
    }

    companion object {
        private const val WIRELESS_TAKING_TIME_MS = 8_000L
        private const val WIRELESS_AUTO_FALLBACK_DELAY_MS = 25_000L
        private const val BASE_RECONNECT_DELAY_MS = 2_000L
        private const val MAX_RECONNECT_ATTEMPTS = 5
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
