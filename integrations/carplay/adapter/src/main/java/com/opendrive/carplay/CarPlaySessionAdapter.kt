package com.opendrive.carplay

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.MotionEvent
import android.view.Surface
import android.view.WindowManager
import com.shilapi.xcertplay.airplay.AirPlayConfig
import com.shilapi.xcertplay.airplay.AirPlayDeviceInfo
import com.shilapi.xcertplay.airplay.AirPlayDisplayConfig
import com.shilapi.xcertplay.airplay.AirPlayDisplaySettings
import com.shilapi.xcertplay.airplay.AirPlayIcon
import com.shilapi.xcertplay.airplay.AirPlayIdentity
import com.shilapi.xcertplay.airplay.AirPlayPhysicalSizeBasis
import com.shilapi.xcertplay.airplay.AirPlaySession
import com.shilapi.xcertplay.airplay.AirPlaySessionListener
import com.shilapi.xcertplay.airplay.CarPlayDisplayScale
import com.shilapi.xcertplay.airplay.CarPlayMediaEngine
import com.shilapi.xcertplay.airplay.PairingStore
import com.shilapi.xcertplay.location.AndroidCarPlayLocationProvider
import com.shilapi.xcertplay.media.AndroidMediaSink
import com.shilapi.xcertplay.media.CarPlayTouchMapper
import com.shilapi.xcertplay.mfi.LocalMfiAuthenticationClient
import com.shilapi.xcertplay.orchestration.CarPlayController
import com.shilapi.xcertplay.orchestration.CarPlayRuntimeConfig
import com.shilapi.xcertplay.orchestration.CarPlayStatus
import com.shilapi.xcertplay.orchestration.CarPlayTransport
import com.shilapi.xcertplay.orchestration.MfiTarget
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode
import com.shilapi.xcertplay.transport.Iap2IdentificationConfig
import com.shilapi.xcertplay.transport.LockdownPairRecord
import com.shilapi.xcertplay.transport.UsbDeviceId
import com.shilapi.xcertplay.vehicle.VehicleDataConfig
import com.shilapi.xcertplay.vehicle.VehicleLocationProvider
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * OpenDrive adapter boundary over xcertplay's CarPlay stack (`CarPlayController` +
 * `AndroidMediaSink` + `CarPlayMediaEngine`).
 */
class CarPlaySessionAdapter(
    context: Context,
    private val onOemHomeRequested: () -> Unit = {},
    private val mediaPcmFilterFactory: (() -> ((ByteArray, Int, Int, Int, Int) -> Unit))? = null,
    private val onStageChanged: (stageCode: Int, detail: String, error: String?) -> Unit = { _, _, _ -> }
) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val lock = Any()
    private val lifecycleExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "OpenDrive-CarPlay-Lifecycle").apply { isDaemon = true }
    }
    private val generationCounter = AtomicInteger(0)

    private val _state = MutableStateFlow(CarPlayAdapterState())
    val state: StateFlow<CarPlayAdapterState> = _state.asStateFlow()

    @Volatile private var controller: CarPlayController? = null
    private var mediaSink: AndroidMediaSink? = null
    private var audioFocus: AndroidMediaSink.AudioFocusSession? = null
    private var locationSource: AndroidCarPlayLocationProvider? = null
    private var locationProvider: VehicleLocationProvider? = null
    private var attachedSurface: Surface? = null
    private var attachedSurfaceWidth: Int = 0
    private var attachedSurfaceHeight: Int = 0
    @Volatile private var streamWidth: Int = 1920
    @Volatile private var streamHeight: Int = 1080
    private var activeMfiMode: CarPlayMfiMode = CarPlayMfiMode.LOCAL_FILES
    @Volatile private var activeTransport: CarPlayTransportMode = CarPlayTransportMode.WIRED
    @Volatile private var activeHotspotMode: CarPlayHotspotMode = CarPlayHotspotMode.WIFI_P2P
    @Volatile private var activeConfig: CarPlayAdapterConfig? = null
    @Volatile private var fallbackNoticeOnStart: String? = null
    @Volatile private var lastCleanupLatch: java.util.concurrent.CountDownLatch? = null

    private fun createSessionListener(generation: Int) = object : AirPlaySessionListener {
        override fun onSessionActive(session: AirPlaySession) {
            if (generation != generationCounter.get()) return
            mediaSink?.requestAudioFocus()
            updateState(
                running = true,
                streaming = true,
                stageCode = CarPlayCoreStage.STREAMING,
                statusText = "Apple CarPlay Active",
                detail = "AirPlay peer ${session.host}",
                errorMessage = null
            )
        }

        override fun onSessionEnded(session: AirPlaySession) {
            if (generation != generationCounter.get()) return
            if (_state.value.stageCode == CarPlayCoreStage.FAILED) return
            updateState(
                running = controller?.isClosed() == false,
                streaming = false,
                stageCode = CarPlayCoreStage.WAITING_FOR_DEVICE,
                statusText = "CarPlay Session Ended",
                detail = session.host,
                errorMessage = null
            )
        }

        override fun onTransportError(message: String) {
            if (generation != generationCounter.get()) return
            releaseActiveResourcesAsync()
            updateState(
                running = false,
                streaming = false,
                stageCode = CarPlayCoreStage.FAILED,
                statusText = "CarPlay Transport Error",
                detail = message,
                errorMessage = message
            )
        }

        override fun onDeviceInfo(session: AirPlaySession, info: AirPlayDeviceInfo) {
            if (generation != generationCounter.get()) return
            _state.update { it.copy(peerName = info.name ?: info.model ?: info.deviceId) }
        }

        override fun onHostUiRequested(session: AirPlaySession) {
            if (generation != generationCounter.get()) return
            onOemHomeRequested()
        }
    }

    fun start(
        config: CarPlayAdapterConfig,
        beforeStartWait: (() -> Unit)? = null
    ): Result<Unit> = startInternal(config, beforeStartWait, fallbackNotice = null)

    fun switchToHotspotFallback(): Boolean {
        val current = activeConfig ?: return false
        if (current.transport != CarPlayTransportMode.WIRELESS) return false
        val fallbackConfig = current.copy(hotspotMode = CarPlayHotspotMode.LOCAL_ONLY_HOTSPOT)
        startInternal(
            config = fallbackConfig,
            beforeStartWait = null,
            fallbackNotice = WIFI_DIRECT_FALLBACK_MESSAGE
        )
        return true
    }

    private fun startInternal(
        config: CarPlayAdapterConfig,
        beforeStartWait: (() -> Unit)? = null,
        fallbackNotice: String? = null
    ): Result<Unit> {
        val preflight = runCatching {
            if (config.mfiMode == CarPlayMfiMode.LOCAL_FILES) {
                require(config.localMfiCertificateUri.isNotBlank() && config.localMfiPrivateKeyUri.isNotBlank()) {
                    "Configure .p7b certificate & .pk8 private key in app/src/main/assets/mfi or Settings."
                }
            }
        }
        if (preflight.isFailure) {
            val err = preflight.exceptionOrNull()!!
            stop()
            val msg = err.message ?: err.javaClass.simpleName
            updateState(
                running = false,
                streaming = false,
                stageCode = CarPlayCoreStage.FAILED,
                statusText = "CarPlay Failed to Start",
                detail = msg,
                errorMessage = msg
            )
            return preflight
        }

        val generation: Int
        val oldController: CarPlayController?
        val oldSink: AndroidMediaSink?
        val oldLocationProvider: VehicleLocationProvider?
        val oldLocationSource: AndroidCarPlayLocationProvider?
        synchronized(lock) {
            generation = generationCounter.incrementAndGet()
            oldController = controller
            oldSink = mediaSink
            oldLocationProvider = locationProvider
            oldLocationSource = locationSource
            controller = null
            mediaSink = null
            locationProvider = null
            locationSource = null
            audioFocus = null
            activeMfiMode = config.mfiMode
            activeTransport = config.transport
            activeHotspotMode = config.hotspotMode
            activeConfig = config
            fallbackNoticeOnStart = fallbackNotice
            val resolvedDisplay = resolveDisplayConfig(config)
            streamWidth = resolvedDisplay.widthPixels
            streamHeight = resolvedDisplay.heightPixels
            _state.update {
                it.copy(
                    hotspotSsid = null,
                    hotspotAddress = null,
                    wifiDirectFallbackRequired = fallbackNotice != null,
                    wifiDirectFallbackMessage = fallbackNotice
                )
            }
            updateState(
                running = true,
                streaming = false,
                stageCode = if (fallbackNotice != null) CarPlayCoreStage.STARTING_WIRELESS else CarPlayCoreStage.DISCOVERING_MFI,
                statusText = when {
                    fallbackNotice != null -> fallbackNotice
                    oldController != null -> "Reconnecting Apple CarPlay..."
                    config.transport == CarPlayTransportMode.WIRELESS && config.hotspotMode == CarPlayHotspotMode.WIFI_P2P ->
                        "Connecting via Wi-Fi Direct"
                    else -> "Starting Apple CarPlay (${config.transport.name})"
                },
                detail = fallbackNotice?.let { "Connect via local hotspot" }
                    ?: "${resolvedDisplay.widthPixels}x${resolvedDisplay.heightPixels}@${resolvedDisplay.fps} · .p7b + .pk8",
                errorMessage = null
            )
        }

        lifecycleExecutor.execute {
            runCatching { beforeStartWait?.invoke() }
            closeResourcesBlocking(oldController, oldSink, oldLocationProvider, oldLocationSource)
            synchronized(lock) {
                if (generation != generationCounter.get()) return@execute
            }
            startFreshOnLifecycleThread(generation, config)
        }
        return Result.success(Unit)
    }

    private fun startFreshOnLifecycleThread(generation: Int, config: CarPlayAdapterConfig) {
        runCatching {
            val focus = AndroidMediaSink.createAudioFocus(appContext).apply {
                setEnabled(config.audioFocusEnabled)
            }
            val resolvedDisplay = synchronized(lock) { resolveDisplayConfig(config) }
            val currentSurface = synchronized(lock) {
                streamWidth = resolvedDisplay.widthPixels
                streamHeight = resolvedDisplay.heightPixels
                attachedSurface
            }
            val audioBufferDurationMs = if (config.transport == CarPlayTransportMode.WIRELESS) {
                260
            } else {
                com.shilapi.xcertplay.media.MainMediaAudioBuffer.DEFAULT_DURATION_MS
            }
            val sink = AndroidMediaSink(
                context = appContext,
                surface = currentSurface,
                videoWidth = resolvedDisplay.widthPixels,
                videoHeight = resolvedDisplay.heightPixels,
                preferSoftwareHevcDecoder = config.preferSoftwareHevc,
                mainMediaAudioBufferDurationMs = audioBufferDurationMs,
                audioFocus = focus,
                mediaPcmFilterFactory = mediaPcmFilterFactory,
                onScreenStreamActiveChanged = { type, active ->
                    if (type == STREAM_TYPE_MAIN_SCREEN && generation == generationCounter.get()) {
                        if (active) {
                            mediaSink?.requestAudioFocus()
                            updateState(
                                running = true,
                                streaming = true,
                                stageCode = CarPlayCoreStage.STREAMING,
                                statusText = "Apple CarPlay Streaming",
                                detail = "${resolvedDisplay.widthPixels}x${resolvedDisplay.heightPixels}@${resolvedDisplay.fps}",
                                errorMessage = null
                            )
                        } else if (_state.value.streaming) {
                            updateState(
                                running = controller?.isClosed() == false,
                                streaming = false,
                                stageCode = _state.value.stageCode,
                                statusText = _state.value.statusText,
                                detail = _state.value.detail,
                                errorMessage = _state.value.errorMessage
                            )
                        }
                    }
                }
            )
            currentSurface?.let { sink.setSurface(STREAM_TYPE_MAIN_SCREEN, it) }

            val mediaEngine = CarPlayMediaEngine(
                sink = sink,
                microphoneEnabled = config.microphoneEnabled
            )
            val runtimeConfig = buildRuntimeConfig(config)
            val airPlayConfig = buildAirPlayConfig(config, resolvedDisplay)
            val identity = loadOrCreateIdentity()
            val pairings = loadPairings()

            val locSource: AndroidCarPlayLocationProvider?
            val locProvider: VehicleLocationProvider?
            if (config.locationReportingEnabled) {
                locSource = AndroidCarPlayLocationProvider(appContext).also { it.start() }
                locProvider = VehicleLocationProvider(
                    locSource,
                    VehicleDataConfig(),
                    SystemClock::elapsedRealtime
                )
            } else {
                locSource = null
                locProvider = null
            }

            val ctrl = CarPlayController(
                context = appContext,
                config = runtimeConfig,
                airPlayConfig = airPlayConfig,
                identity = identity,
                pairings = pairings,
                listener = createSessionListener(generation),
                media = mediaEngine,
                reportStatus = { status ->
                    if (generation == generationCounter.get()) {
                        handleControllerStatus(status)
                    }
                },
                loadPairRecord = ::loadLockdownRecord,
                savePairRecord = ::saveLockdownRecord,
                clearPairRecord = ::clearLockdownRecord,
                locationProvider = locProvider
            )

            val shouldStart = synchronized(lock) {
                if (generation != generationCounter.get()) {
                    false
                } else {
                    audioFocus = focus
                    mediaSink = sink
                    locationSource = locSource
                    locationProvider = locProvider
                    controller = ctrl
                    attachedSurface?.let { sink.setSurface(STREAM_TYPE_MAIN_SCREEN, it) }
                    true
                }
            }
            if (!shouldStart) {
                ctrl.close()
                ctrl.awaitClosed(CONTROLLER_CLOSE_TIMEOUT_MILLIS)
                runCatching { locProvider?.close() }
                runCatching { locSource?.close() }
                runCatching { sink.close() }
                return
            }
            ctrl.start()
        }.onFailure { err ->
            if (generation == generationCounter.get()) {
                releaseActiveResourcesAsync()
                val msg = err.message ?: err.javaClass.simpleName
                updateState(
                    running = false,
                    streaming = false,
                    stageCode = CarPlayCoreStage.FAILED,
                    statusText = "CarPlay Failed to Start",
                    detail = msg,
                    errorMessage = msg
                )
            }
        }
    }

    fun stop() {
        val oldController: CarPlayController?
        val oldSink: AndroidMediaSink?
        val oldLocationProvider: VehicleLocationProvider?
        val oldLocationSource: AndroidCarPlayLocationProvider?
        val cleanupDone = java.util.concurrent.CountDownLatch(1)
        synchronized(lock) {
            generationCounter.incrementAndGet()
            oldController = controller
            oldSink = mediaSink
            oldLocationProvider = locationProvider
            oldLocationSource = locationSource
            controller = null
            mediaSink = null
            locationProvider = null
            locationSource = null
            audioFocus = null
            activeConfig = null
            fallbackNoticeOnStart = null
            lastCleanupLatch = cleanupDone
            _state.update {
                it.copy(
                    hotspotSsid = null,
                    hotspotAddress = null,
                    wifiDirectFallbackRequired = false,
                    wifiDirectFallbackMessage = null
                )
            }
            updateState(
                running = false,
                streaming = false,
                stageCode = CarPlayCoreStage.IDLE,
                statusText = "Idle",
                detail = "",
                errorMessage = null
            )
        }
        lifecycleExecutor.execute {
            try {
                runCatching { oldController?.sendTouch(emptyList()) }
                closeResourcesBlocking(oldController, oldSink, oldLocationProvider, oldLocationSource)
            } finally {
                cleanupDone.countDown()
            }
        }
    }

    fun awaitStopped(timeoutMillis: Long) {
        val latch = lastCleanupLatch ?: return
        runCatching { latch.await(timeoutMillis, java.util.concurrent.TimeUnit.MILLISECONDS) }
    }

    fun attachSurface(surface: Surface, width: Int, height: Int) = synchronized(lock) {
        attachedSurface = surface
        if (width > 0 && height > 0) {
            attachedSurfaceWidth = width
            attachedSurfaceHeight = height
        }
        mediaSink?.setSurface(STREAM_TYPE_MAIN_SCREEN, surface)
    }

    /**
     * Returns the full-screen pixel dimensions of the current head-unit display.
     */
    fun detectNativeDisplaySize(): Pair<Int, Int> {
        val wm = appContext.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        if (wm != null) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val bounds = wm.currentWindowMetrics.bounds
                if (bounds.width() > 0 && bounds.height() > 0) {
                    return toEven(bounds.width()) to toEven(bounds.height())
                }
            } else {
                @Suppress("DEPRECATION")
                val metrics = DisplayMetrics()
                @Suppress("DEPRECATION")
                wm.defaultDisplay?.getRealMetrics(metrics)
                if (metrics.widthPixels > 0 && metrics.heightPixels > 0) {
                    return toEven(metrics.widthPixels) to toEven(metrics.heightPixels)
                }
            }
        }
        val resMetrics = appContext.resources.displayMetrics
        if (resMetrics.widthPixels > 0 && resMetrics.heightPixels > 0) {
            return toEven(resMetrics.widthPixels) to toEven(resMetrics.heightPixels)
        }
        return 1920 to 1080
    }

    fun detachSurface(surface: Surface) = synchronized(lock) {
        if (attachedSurface === surface) {
            attachedSurface = null
            attachedSurfaceWidth = 0
            attachedSurfaceHeight = 0
        }
        mediaSink?.clearSurface(STREAM_TYPE_MAIN_SCREEN, surface)
    }

    fun dispatchTouch(event: MotionEvent, viewWidth: Int, viewHeight: Int): Boolean {
        val ctrl = controller ?: return false
        if (viewWidth <= 0 || viewHeight <= 0) return false
        val contacts = CarPlayTouchMapper.contacts(
            event = event,
            viewWidth = viewWidth,
            viewHeight = viewHeight,
            streamWidth = streamWidth,
            streamHeight = streamHeight
        )
        return ctrl.sendTouch(contacts)
    }

    fun cancelTouch() {
        controller?.sendTouch(emptyList())
    }

    fun requestKeyframe(): Boolean =
        mediaSink?.requestKeyFrame(STREAM_TYPE_MAIN_SCREEN) ?: false

    fun reconnectMfi() {
        controller?.reconnectMfi()
    }

    fun reconnectPhone() {
        controller?.reconnectIphone()
    }

    /**
     * Validates that the selected DER PKCS#7 (`.p7b`) certificate and unencrypted DER PKCS#8
     * (`.pk8`) private key are readable and form a matching cryptographic pair.
     *
     * @return the protocol major version (`3` for EC AuthV3, `2` for RSA AuthV2) on success.
     */
    fun validateLocalCredentials(certificateUri: String, privateKeyUri: String): Result<Int> =
        runCatching {
            require(certificateUri.isNotBlank()) { "Select a .p7b certificate file" }
            require(privateKeyUri.isNotBlank()) { "Select a .pk8 private key file" }
            val resolver = appContext.contentResolver
            val certUri = Uri.parse(certificateUri)
            val keyUri = Uri.parse(privateKeyUri)
            val client = resolver.openInputStream(certUri)?.use { certInput ->
                resolver.openInputStream(keyUri)?.use { keyInput ->
                    LocalMfiAuthenticationClient.load(certInput, keyInput)
                } ?: error("Cannot open .pk8 private key")
            } ?: error("Cannot open .p7b certificate")
            client.protocolMajor()
        }

    private fun releaseActiveResourcesAsync() {
        val oldController: CarPlayController?
        val oldSink: AndroidMediaSink?
        val oldLocationProvider: VehicleLocationProvider?
        val oldLocationSource: AndroidCarPlayLocationProvider?
        synchronized(lock) {
            oldController = controller
            oldSink = mediaSink
            oldLocationProvider = locationProvider
            oldLocationSource = locationSource
            controller = null
            mediaSink = null
            locationProvider = null
            locationSource = null
            audioFocus = null
            oldController?.close()
        }
        if (oldController != null || oldSink != null || oldLocationProvider != null || oldLocationSource != null) {
            lifecycleExecutor.execute {
                closeResourcesBlocking(oldController, oldSink, oldLocationProvider, oldLocationSource)
            }
        }
    }

    private fun closeResourcesBlocking(
        oldController: CarPlayController?,
        oldSink: AndroidMediaSink?,
        oldLocationProvider: VehicleLocationProvider?,
        oldLocationSource: AndroidCarPlayLocationProvider?
    ) {
        runCatching { oldController?.close() }
        runCatching { oldController?.awaitClosed(CONTROLLER_CLOSE_TIMEOUT_MILLIS) }
        runCatching { oldLocationProvider?.close() }
        runCatching { oldLocationSource?.close() }
        runCatching { oldSink?.close() }
    }

    private fun handleControllerStatus(status: CarPlayStatus) {
        when (status) {
            CarPlayStatus.DiscoveringMfi -> updateState(
                running = true,
                streaming = false,
                stageCode = CarPlayCoreStage.DISCOVERING_MFI,
                statusText = if (activeMfiMode == CarPlayMfiMode.LOCAL_FILES) {
                    "Loading .p7b / .pk8 Credentials"
                } else {
                    "Loading CarPlay Auth"
                },
                detail = if (activeMfiMode == CarPlayMfiMode.LOCAL_FILES) {
                    "Verifying PKCS#7 (.p7b) + PKCS#8 (.pk8)"
                } else {
                    "Initializing ${activeMfiMode.name}"
                },
                errorMessage = null
            )
            CarPlayStatus.WaitingForMfi -> updateState(
                running = true,
                streaming = false,
                stageCode = CarPlayCoreStage.DISCOVERING_MFI,
                statusText = if (activeMfiMode == CarPlayMfiMode.LOCAL_FILES) {
                    "Waiting for .p7b / .pk8 Credentials"
                } else {
                    "Waiting for CarPlay Auth Target"
                },
                detail = if (activeMfiMode == CarPlayMfiMode.LOCAL_FILES) {
                    "Select valid .p7b & .pk8 files in Settings"
                } else {
                    "Connect configured auth target or switch to Local .p7b/.pk8"
                },
                errorMessage = null
            )
            CarPlayStatus.RequestingMfiPermission -> updateState(
                running = true,
                streaming = false,
                stageCode = CarPlayCoreStage.AUTHENTICATING_MFI,
                statusText = "Requesting Auth USB Permission",
                detail = "Grant USB permission prompt",
                errorMessage = null
            )
            CarPlayStatus.MfiReady -> updateState(
                running = true,
                streaming = false,
                stageCode = CarPlayCoreStage.AUTHENTICATING_MFI,
                statusText = if (activeMfiMode == CarPlayMfiMode.LOCAL_FILES) {
                    "CarPlay Credentials Ready"
                } else {
                    "CarPlay Auth Ready"
                },
                detail = if (activeMfiMode == CarPlayMfiMode.LOCAL_FILES) {
                    ".p7b + .pk8 authentication ready"
                } else {
                    "Authentication channel ready"
                },
                errorMessage = null
            )
            CarPlayStatus.StartingHotspot -> updateState(
                running = true,
                streaming = false,
                stageCode = CarPlayCoreStage.STARTING_WIRELESS,
                statusText = when {
                    _state.value.wifiDirectFallbackRequired ->
                        _state.value.wifiDirectFallbackMessage ?: WIFI_DIRECT_FALLBACK_MESSAGE
                    activeHotspotMode == CarPlayHotspotMode.WIFI_P2P -> "Connecting via Wi-Fi Direct"
                    activeHotspotMode == CarPlayHotspotMode.LOCAL_ONLY_HOTSPOT -> "Connecting via Local Hotspot"
                    else -> "Starting CarPlay Wireless Hotspot"
                },
                detail = when {
                    _state.value.wifiDirectFallbackRequired -> "Connect via local hotspot"
                    activeHotspotMode == CarPlayHotspotMode.WIFI_P2P -> "Starting Wi-Fi Direct..."
                    else -> "Starting Hotspot..."
                },
                errorMessage = null
            )
            is CarPlayStatus.WifiDirectFallbackRequired -> {
                _state.update {
                    it.copy(
                        running = true,
                        streaming = false,
                        stageCode = CarPlayCoreStage.STARTING_WIRELESS,
                        statusText = status.message,
                        detail = "Connect via local hotspot",
                        wifiDirectFallbackRequired = true,
                        wifiDirectFallbackMessage = status.message,
                        errorMessage = null
                    )
                }
                onStageChanged(CarPlayCoreStage.STARTING_WIRELESS, status.message, null)
            }
            is CarPlayStatus.HotspotReady -> {
                val hotspotDetail = "${status.band} · ${status.ssid}"
                _state.update {
                    it.copy(
                        hotspotSsid = status.ssid,
                        hotspotAddress = status.address,
                        detail = hotspotDetail
                    )
                }
                onStageChanged(CarPlayCoreStage.STARTING_WIRELESS, hotspotDetail, null)
            }
            CarPlayStatus.WaitingForPairedIphone,
            CarPlayStatus.WaitingForIphone,
            CarPlayStatus.DiscoveringIphone -> {
                val cur = _state.value
                val wirelessWifiDirect = activeTransport == CarPlayTransportMode.WIRELESS &&
                    activeHotspotMode == CarPlayHotspotMode.WIFI_P2P &&
                    !cur.wifiDirectFallbackRequired
                val fallbackActive = activeTransport == CarPlayTransportMode.WIRELESS &&
                    cur.wifiDirectFallbackRequired
                updateState(
                    running = true,
                    streaming = false,
                    stageCode = CarPlayCoreStage.WAITING_FOR_DEVICE,
                    statusText = when {
                        fallbackActive -> cur.wifiDirectFallbackMessage ?: WIFI_DIRECT_FALLBACK_MESSAGE
                        wirelessWifiDirect -> "Connecting via Wi-Fi Direct"
                        else -> "Waiting for iPhone"
                    },
                    detail = when {
                        fallbackActive -> cur.hotspotSsid?.let { "Local Hotspot · $it" } ?: "Connect via local hotspot"
                        wirelessWifiDirect -> cur.hotspotSsid?.let { "Wi-Fi: $it · Waiting for iPhone Bluetooth" }
                            ?: "Waiting for iPhone Bluetooth"
                        else -> status.javaClass.simpleName
                    },
                    errorMessage = null
                )
            }
            CarPlayStatus.RequestingIphonePermission -> updateState(
                running = true,
                streaming = false,
                stageCode = CarPlayCoreStage.WAITING_FOR_DEVICE,
                statusText = "Requesting iPhone USB Permission",
                detail = "Approve USB access on head unit",
                errorMessage = null
            )
            CarPlayStatus.WaitingForReenumeration,
            CarPlayStatus.SelectingConfiguration,
            CarPlayStatus.OpeningDataPaths,
            CarPlayStatus.ConnectingBluetooth -> {
                val cur = _state.value
                val wirelessWifiDirect = activeTransport == CarPlayTransportMode.WIRELESS &&
                    activeHotspotMode == CarPlayHotspotMode.WIFI_P2P &&
                    !cur.wifiDirectFallbackRequired &&
                    status == CarPlayStatus.ConnectingBluetooth
                val fallbackActive = activeTransport == CarPlayTransportMode.WIRELESS &&
                    cur.wifiDirectFallbackRequired &&
                    status == CarPlayStatus.ConnectingBluetooth
                updateState(
                    running = true,
                    streaming = false,
                    stageCode = CarPlayCoreStage.HANDSHAKING_IAP2,
                    statusText = when {
                        fallbackActive -> cur.wifiDirectFallbackMessage ?: WIFI_DIRECT_FALLBACK_MESSAGE
                        wirelessWifiDirect -> "Connecting via Wi-Fi Direct"
                        else -> "Connecting to iPhone"
                    },
                    detail = when {
                        fallbackActive -> cur.hotspotSsid?.let { "Local Hotspot · $it" } ?: "Connect via local hotspot"
                        wirelessWifiDirect -> cur.hotspotSsid?.let { "Wi-Fi: $it · Connecting Bluetooth" }
                            ?: "Connecting Bluetooth"
                        else -> status.javaClass.simpleName
                    },
                    errorMessage = null
                )
            }
            CarPlayStatus.Pairing,
            CarPlayStatus.ConnectingControl,
            CarPlayStatus.RunningControl,
            CarPlayStatus.RunningWireless -> updateState(
                running = true,
                streaming = false,
                stageCode = CarPlayCoreStage.HANDSHAKING_IAP2,
                statusText = "iAP2 Control & Pairing",
                detail = status.javaClass.simpleName,
                errorMessage = null
            )
            CarPlayStatus.AttachingNetwork,
            CarPlayStatus.WirelessActive,
            CarPlayStatus.WirelessActiveFallback -> updateState(
                running = true,
                streaming = _state.value.streaming,
                stageCode = if (status == CarPlayStatus.WirelessActive || status == CarPlayStatus.WirelessActiveFallback) {
                    if (_state.value.streaming) CarPlayCoreStage.STREAMING else CarPlayCoreStage.HANDSHAKING_AIRPLAY
                } else {
                    CarPlayCoreStage.HANDSHAKING_AIRPLAY
                },
                statusText = if (_state.value.streaming) _state.value.statusText else "Starting AirPlay CarPlay Session",
                detail = status.javaClass.simpleName,
                errorMessage = null
            )
            CarPlayStatus.ControlEnded -> updateState(
                running = true,
                streaming = false,
                stageCode = CarPlayCoreStage.WAITING_FOR_DEVICE,
                statusText = "iPhone Disconnected",
                detail = "Waiting for reconnect",
                errorMessage = null
            )
            is CarPlayStatus.Failed -> {
                val retryable = status.startupFailure?.retryable ?: true
                releaseActiveResourcesAsync()
                updateState(
                    running = false,
                    streaming = false,
                    stageCode = CarPlayCoreStage.FAILED,
                    statusText = "CarPlay Failed",
                    detail = status.message,
                    errorMessage = status.message,
                    retryableError = retryable
                )
            }
        }
    }

    private fun updateState(
        running: Boolean,
        streaming: Boolean,
        stageCode: Int,
        statusText: String,
        detail: String,
        errorMessage: String?,
        retryableError: Boolean = true
    ) {
        _state.update {
            it.copy(
                running = running,
                streaming = streaming,
                stageCode = stageCode,
                statusText = statusText,
                detail = detail,
                streamWidth = streamWidth,
                streamHeight = streamHeight,
                errorMessage = errorMessage,
                retryableError = retryableError
            )
        }
        onStageChanged(stageCode, detail, errorMessage)
    }

    private fun buildRuntimeConfig(config: CarPlayAdapterConfig): CarPlayRuntimeConfig {
        val mfiTarget = when (config.mfiMode) {
            CarPlayMfiMode.USB_CH341 -> MfiTarget.USB_CH341
            CarPlayMfiMode.LINUX_I2C -> MfiTarget.I2C
            CarPlayMfiMode.LOCAL_FILES -> MfiTarget.LOCAL_FILES
            CarPlayMfiMode.REMOTE -> MfiTarget.REMOTE
        }
        val transport = when (config.transport) {
            CarPlayTransportMode.WIRED -> CarPlayTransport.WIRED
            CarPlayTransportMode.WIRELESS -> CarPlayTransport.WIRELESS
        }
        val hotspotMode = when (config.hotspotMode) {
            CarPlayHotspotMode.WIFI_P2P -> WirelessHotspotMode.WIFI_P2P
            CarPlayHotspotMode.LOCAL_ONLY_HOTSPOT -> WirelessHotspotMode.LOCAL_ONLY_HOTSPOT
            CarPlayHotspotMode.MANUAL -> WirelessHotspotMode.MANUAL
        }

        return CarPlayRuntimeConfig(
            mfiTarget = mfiTarget,
            ch341Devices = if (mfiTarget == MfiTarget.USB_CH341) {
                listOf(UsbDeviceId(config.ch341VendorId, config.ch341ProductId))
            } else {
                emptyList()
            },
            ch341MfiResetGpio = config.ch341ResetGpio,
            linuxI2cPath = if (mfiTarget == MfiTarget.I2C) config.linuxI2cPath else null,
            remoteMfiServer = if (mfiTarget == MfiTarget.REMOTE) config.remoteMfiServer else null,
            remoteMfiToken = config.remoteMfiToken.takeIf { it.isNotBlank() },
            localMfiCertificateUri = if (mfiTarget == MfiTarget.LOCAL_FILES) config.localMfiCertificateUri else null,
            localMfiPrivateKeyUri = if (mfiTarget == MfiTarget.LOCAL_FILES) config.localMfiPrivateKeyUri else null,
            identification = Iap2IdentificationConfig(
                name = config.oemLabel.ifBlank { "OpenDrive" },
                modelIdentifier = config.model.ifBlank { "OpenDrive" },
                manufacturer = config.manufacturer.ifBlank { "OpenDrive" },
                serialNumber = "OPENDRIVE001",
                firmwareVersion = "1.1.1",
                hardwareVersion = "1.0",
                carPlayUsbInterfaceNumber = 3,
                externalAccessoryProtocol = "com.opendrive",
                locationInformationEnabled = config.locationReportingEnabled
            ),
            label = "OpenDrive",
            hostName = "opendrive",
            transport = transport,
            wirelessHotspotMode = hotspotMode,
            manualHotspotSsid = config.manualHotspotSsid.takeIf { it.isNotBlank() },
            manualHotspotPassphrase = config.manualHotspotPassphrase.takeIf { it.isNotBlank() },
            wirelessBluetoothDeviceAddress = config.targetBluetoothAddress.takeIf { it.isNotBlank() },
            locationReportingEnabled = config.locationReportingEnabled
        )
    }

    private fun resolveDisplayConfig(config: CarPlayAdapterConfig): AirPlayDisplayConfig {
        val (baseW, baseH) = when (config.resolutionPreset) {
            CarPlayResolutionPreset.NATIVE -> {
                if (attachedSurfaceWidth >= 320 && attachedSurfaceHeight >= 240) {
                    toEven(attachedSurfaceWidth) to toEven(attachedSurfaceHeight)
                } else {
                    detectNativeDisplaySize()
                }
            }
            CarPlayResolutionPreset.CUSTOM ->
                toEven(config.widthPixels.coerceAtLeast(320)) to toEven(config.heightPixels.coerceAtLeast(240))
            else ->
                config.resolutionPreset.widthPixels to config.resolutionPreset.heightPixels
        }
        val sanitizedFps = AirPlayDisplaySettings.sanitizeFps(config.fps)
        val rawDisplay = AirPlayDisplayConfig(
            widthPixels = baseW.coerceAtLeast(320),
            heightPixels = baseH.coerceAtLeast(240),
            fps = sanitizedFps
        )
        val scaled = CarPlayDisplayScale.apply(rawDisplay, config.displayScaleTenths)
        val adaptiveReferenceMm = ((200.0 * baseW / 1920.0).toInt()).coerceIn(100, 400)
        val phys = AirPlayDisplaySettings.resolvePhysicalSizeMm(
            currentWidthPixels = scaled.widthPixels,
            currentHeightPixels = scaled.heightPixels,
            maximumWidthPixels = baseW.coerceAtLeast(320),
            maximumHeightPixels = baseH.coerceAtLeast(240),
            referenceMillimeters = AirPlayDisplaySettings.sanitizeWidthPhysicalMm(adaptiveReferenceMm),
            basis = AirPlayPhysicalSizeBasis.WIDTH
        )
        return scaled.copy(
            widthPhysicalMm = phys.widthMm,
            heightPhysicalMm = phys.heightMm,
            fps = sanitizedFps
        )
    }

    private fun toEven(pixels: Int): Int = if (pixels % 2 == 0) pixels else pixels + 1

    private fun buildAirPlayConfig(
        config: CarPlayAdapterConfig,
        display: AirPlayDisplayConfig
    ): AirPlayConfig {
        return AirPlayConfig(
            deviceName = config.oemLabel.ifBlank { "OpenDrive" },
            deviceId = "02:00:00:00:00:02",
            btMac = "02:00:00:00:00:01",
            sourceVersion = "950.7.1",
            main = display,
            rightHandDrive = config.rightHandDrive,
            hevc = config.hevcEnabled,
            microphone = config.microphoneEnabled,
            manufacturer = config.manufacturer.ifBlank { "OpenDrive" },
            model = config.model.ifBlank { "OpenDrive" },
            oemLabel = config.oemLabel.ifBlank { "OpenDrive" },
            icons = listOf(createOemIcon(config.oemIconPath))
        )
    }

    private fun createOemIcon(customIconPath: String): AirPlayIcon {
        if (customIconPath.isNotBlank()) {
            val file = File(customIconPath)
            if (file.isFile) {
                val decoded = runCatching { BitmapFactory.decodeFile(file.absolutePath) }.getOrNull()
                if (decoded != null) {
                    val square = scaleToSquareBitmap(decoded, 120)
                    if (square !== decoded) decoded.recycle()
                    val stream = ByteArrayOutputStream()
                    square.compress(Bitmap.CompressFormat.PNG, 100, stream)
                    val w = square.width
                    val h = square.height
                    square.recycle()
                    return AirPlayIcon(w, h, stream.toByteArray())
                }
            }
        }
        return createDefaultSquareIcon()
    }

    private fun scaleToSquareBitmap(src: Bitmap, targetSize: Int): Bitmap {
        val side = minOf(src.width, src.height).coerceAtLeast(1)
        val x = (src.width - side) / 2
        val y = (src.height - side) / 2
        val cropped = if (src.width == side && src.height == side) {
            src
        } else {
            Bitmap.createBitmap(src, x, y, side, side)
        }
        return if (cropped.width == targetSize && cropped.height == targetSize) {
            cropped
        } else {
            val scaled = Bitmap.createScaledBitmap(cropped, targetSize, targetSize, true)
            if (cropped !== src) cropped.recycle()
            scaled
        }
    }

    private fun createDefaultSquareIcon(): AirPlayIcon {
        val size = 120
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val drawable = runCatching {
            appContext.packageManager.getApplicationIcon(appContext.packageName)
        }.getOrNull()
        if (drawable != null) {
            val canvas = Canvas(bmp)
            drawable.setBounds(0, 0, size, size)
            drawable.draw(canvas)
        } else {
            bmp.eraseColor(0xFF102133.toInt())
        }
        val stream = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.PNG, 100, stream)
        bmp.recycle()
        return AirPlayIcon(size, size, stream.toByteArray())
    }

    private fun loadOrCreateIdentity(): AirPlayIdentity {
        val priv = prefs.getString(KEY_IDENT_PRIVATE, null)
        val pub = prefs.getString(KEY_IDENT_PUBLIC, null)
        val pid = prefs.getString(KEY_PAIRING_ID, null)
        if (priv != null && pub != null && pid != null) {
            return AirPlayIdentity(priv.decodeHex(), pub.decodeHex(), pid)
        }
        return AirPlayIdentity.generate().also { id ->
            prefs.edit()
                .putString(KEY_IDENT_PRIVATE, id.privateKey.toHex())
                .putString(KEY_IDENT_PUBLIC, id.publicKey.toHex())
                .putString(KEY_PAIRING_ID, id.pairingId)
                .apply()
        }
    }

    private fun loadPairings(): PairingStore {
        val store = PairingStore { id, key ->
            val ids = prefs.getStringSet(KEY_PAIRING_IDS, emptySet()).orEmpty().toMutableSet()
            ids.add(id)
            prefs.edit()
                .putString("pairing.$id", key.toHex())
                .putStringSet(KEY_PAIRING_IDS, ids)
                .apply()
        }
        for (id in prefs.getStringSet(KEY_PAIRING_IDS, emptySet()).orEmpty()) {
            prefs.getString("pairing.$id", null)?.let { store.save(id, it.decodeHex()) }
        }
        return store
    }

    private fun loadLockdownRecord(): LockdownPairRecord? {
        val hostId = prefs.getString(KEY_LOCKDOWN_HOST_ID, null) ?: return null
        val systemBuid = prefs.getString(KEY_LOCKDOWN_SYSTEM_BUID, null) ?: return null
        val wifiMac = prefs.getString(KEY_LOCKDOWN_WIFI_MAC, null) ?: return null
        val devicePublic = prefs.getString(KEY_LOCKDOWN_DEVICE_PUBLIC, null) ?: return null
        val deviceCert = prefs.getString(KEY_LOCKDOWN_DEVICE_CERT, null) ?: return null
        val hostPrivate = prefs.getString(KEY_LOCKDOWN_HOST_PRIVATE, null) ?: return null
        val hostCert = prefs.getString(KEY_LOCKDOWN_HOST_CERT, null) ?: return null
        val rootPrivate = prefs.getString(KEY_LOCKDOWN_ROOT_PRIVATE, null) ?: return null
        val rootCert = prefs.getString(KEY_LOCKDOWN_ROOT_CERT, null) ?: return null
        return runCatching {
            LockdownPairRecord.restore(
                hostId = hostId,
                systemBuid = systemBuid,
                wifiMacAddress = wifiMac,
                devicePublicKeyPem = devicePublic.decodeHex(),
                deviceCertificatePem = deviceCert.decodeHex(),
                hostPrivateKeyPem = hostPrivate.decodeHex(),
                hostCertificatePem = hostCert.decodeHex(),
                rootPrivateKeyPem = rootPrivate.decodeHex(),
                rootCertificatePem = rootCert.decodeHex()
            )
        }.getOrNull()
    }

    private fun saveLockdownRecord(record: LockdownPairRecord) {
        prefs.edit()
            .putString(KEY_LOCKDOWN_HOST_ID, record.hostId)
            .putString(KEY_LOCKDOWN_SYSTEM_BUID, record.systemBuid)
            .putString(KEY_LOCKDOWN_WIFI_MAC, record.wifiMacAddress)
            .putString(KEY_LOCKDOWN_DEVICE_PUBLIC, record.devicePublicKeyPem.toHex())
            .putString(KEY_LOCKDOWN_DEVICE_CERT, record.deviceCertificatePem.toHex())
            .putString(KEY_LOCKDOWN_HOST_PRIVATE, record.hostPrivateKeyPem.toHex())
            .putString(KEY_LOCKDOWN_HOST_CERT, record.hostCertificatePem.toHex())
            .putString(KEY_LOCKDOWN_ROOT_PRIVATE, record.rootPrivateKeyPem.toHex())
            .putString(KEY_LOCKDOWN_ROOT_CERT, record.rootCertificatePem.toHex())
            .apply()
    }

    private fun clearLockdownRecord() {
        prefs.edit()
            .remove(KEY_LOCKDOWN_HOST_ID)
            .remove(KEY_LOCKDOWN_SYSTEM_BUID)
            .remove(KEY_LOCKDOWN_WIFI_MAC)
            .remove(KEY_LOCKDOWN_DEVICE_PUBLIC)
            .remove(KEY_LOCKDOWN_DEVICE_CERT)
            .remove(KEY_LOCKDOWN_HOST_PRIVATE)
            .remove(KEY_LOCKDOWN_HOST_CERT)
            .remove(KEY_LOCKDOWN_ROOT_PRIVATE)
            .remove(KEY_LOCKDOWN_ROOT_CERT)
            .apply()
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun String.decodeHex(): ByteArray {
        require(length % 2 == 0) { "hex string must have even length" }
        return ByteArray(length / 2) { idx ->
            substring(idx * 2, idx * 2 + 2).toInt(16).toByte()
        }
    }

    private companion object {
        const val STREAM_TYPE_MAIN_SCREEN = 110
        const val CONTROLLER_CLOSE_TIMEOUT_MILLIS = 7_500L
        const val WIFI_DIRECT_FALLBACK_MESSAGE =
            "Looks like something went wrong or this headunit doesn't support Wi-Fi Direct. Connect via local hotspot"
        const val PREFS_NAME = "opendrive_carplay_prefs"
        const val KEY_IDENT_PRIVATE = "identity_private"
        const val KEY_IDENT_PUBLIC = "identity_public"
        const val KEY_PAIRING_ID = "pairing_id"
        const val KEY_PAIRING_IDS = "pairing_ids"
        const val KEY_LOCKDOWN_HOST_ID = "lockdown_host_id"
        const val KEY_LOCKDOWN_SYSTEM_BUID = "lockdown_system_buid"
        const val KEY_LOCKDOWN_WIFI_MAC = "lockdown_wifi_mac"
        const val KEY_LOCKDOWN_DEVICE_PUBLIC = "lockdown_device_public"
        const val KEY_LOCKDOWN_DEVICE_CERT = "lockdown_device_cert"
        const val KEY_LOCKDOWN_HOST_PRIVATE = "lockdown_host_private"
        const val KEY_LOCKDOWN_HOST_CERT = "lockdown_host_cert"
        const val KEY_LOCKDOWN_ROOT_PRIVATE = "lockdown_root_private"
        const val KEY_LOCKDOWN_ROOT_CERT = "lockdown_root_cert"
    }
}
