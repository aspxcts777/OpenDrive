package com.opendrive.androidauto

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.MotionEvent
import android.view.Surface
import android.view.WindowManager
import com.andrerinas.openheadunit.connection.projection.ProjectionConnection
import com.andrerinas.openheadunit.connection.projection.SocketProjectionConnection
import com.andrerinas.openheadunit.connection.projection.StandardUsbProjectionConnection
import com.andrerinas.openheadunit.connection.usb.UsbAccessoryMode
import com.andrerinas.openheadunit.connection.usb.UsbDeviceCompat
import com.andrerinas.openheadunit.connection.usb.UsbPermissionThrottle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * OpenDrive adapter boundary over open-headunit's Android Auto stack.
 */
class AndroidAutoSessionAdapter(
    context: Context,
    private val onOemHomeRequested: () -> Unit = {},
    private val mediaPcmFilterFactory: (() -> ((ByteArray, Int, Int, Int, Int) -> Unit))? = null,
    private val onStageChanged: (stageCode: Int, detail: String, error: String?) -> Unit = { _, _, _ -> }
) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private val lifecycleExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "OpenDrive-AA-Lifecycle").apply { isDaemon = true }
    }
    private val generationCounter = AtomicInteger(0)

    private val _state = MutableStateFlow(AndroidAutoAdapterState())
    val state: StateFlow<AndroidAutoAdapterState> = _state.asStateFlow()

    private var activeJob: Job? = null
    @Volatile private var wirelessManager: AndroidAutoWirelessManager? = null
    @Volatile private var protocolRunner: AndroidAutoProtocolRunner? = null
    @Volatile private var lastCleanupLatch: java.util.concurrent.CountDownLatch? = null
    @Volatile private var attachedSurface: Surface? = null
    @Volatile private var attachedSurfaceWidth: Int = 0
    @Volatile private var attachedSurfaceHeight: Int = 0
    private var activeConfig: AndroidAutoAdapterConfig = AndroidAutoAdapterConfig()
    @Volatile private var resolvedWidth: Int = 1280
    @Volatile private var resolvedHeight: Int = 720
    private val lastAoaSwitchAtMs = java.util.concurrent.ConcurrentHashMap<Int, Long>()
    private val lastPermissionPromptAtMs = java.util.concurrent.ConcurrentHashMap<Int, Long>()

    fun notifyUsbPermissionResult(deviceId: Int) {
        lastPermissionPromptAtMs.remove(deviceId)
        UsbPermissionThrottle.clear(deviceId)
    }

    fun notifyUsbDetached(deviceId: Int) {
        lastAoaSwitchAtMs.remove(deviceId)
        lastPermissionPromptAtMs.remove(deviceId)
        UsbPermissionThrottle.clear(deviceId)
    }

    fun start(
        config: AndroidAutoAdapterConfig,
        usbDevice: UsbDevice? = null,
        beforeStartWait: (() -> Unit)? = null
    ): Result<Unit> {
        val generation: Int
        val oldJob: Job?
        val oldRunner: AndroidAutoProtocolRunner?
        val oldWireless: AndroidAutoWirelessManager?
        synchronized(lock) {
            generation = generationCounter.incrementAndGet()
            oldJob = activeJob
            oldRunner = protocolRunner
            oldWireless = wirelessManager
            activeJob = null
            protocolRunner = null
            wirelessManager = null
            activeConfig = config
            oldJob?.cancel()
            val resolved = resolveDisplayConfig(config)
            resolvedWidth = resolved.width
            resolvedHeight = resolved.height
            _state.update {
                it.copy(
                    running = true,
                    streaming = false,
                    stageCode = AndroidAutoCoreStage.WAITING_FOR_TRANSPORT,
                    statusText = if (oldRunner != null || oldWireless != null) {
                        "Reconnecting Android Auto..."
                    } else {
                        "Starting Android Auto..."
                    },
                    detail = "${resolved.width}x${resolved.height}@${config.fps} · ${config.transport.name}",
                    videoWidth = resolved.width,
                    videoHeight = resolved.height,
                    wifiDirectFallbackRequired = false,
                    wifiDirectFallbackMessage = null,
                    errorMessage = null
                )
            }
        }

        lifecycleExecutor.execute {
            runCatching { beforeStartWait?.invoke() }
            runCatching { oldRunner?.close() }
            runCatching { oldWireless?.close() }
            runCatching { oldRunner?.awaitStopped(2_000L) }
            runCatching { oldWireless?.awaitClosed(2_000L) }
            synchronized(lock) {
                if (generation != generationCounter.get()) return@execute
            }
            runCatching {
                when (config.transport) {
                    AndroidAutoTransportMode.WIRED_USB -> startWiredUsb(generation, config, usbDevice)
                    AndroidAutoTransportMode.HEADUNIT_SERVER_TCP -> startTcpClient(generation, config)
                    AndroidAutoTransportMode.WIRELESS_NATIVE -> startWirelessNative(generation, config)
                }
            }.onFailure { err ->
                if (generation == generationCounter.get()) {
                    val msg = err.message ?: err.javaClass.simpleName
                    updateState(
                        running = false,
                        streaming = false,
                        stageCode = AndroidAutoCoreStage.FAILED,
                        statusText = "Android Auto Failed",
                        detail = msg,
                        errorMessage = msg
                    )
                }
            }
        }
        return Result.success(Unit)
    }

    fun stop() {
        val oldJob: Job?
        val oldRunner: AndroidAutoProtocolRunner?
        val oldWireless: AndroidAutoWirelessManager?
        val cleanupDone = java.util.concurrent.CountDownLatch(1)
        synchronized(lock) {
            generationCounter.incrementAndGet()
            oldJob = activeJob
            oldRunner = protocolRunner
            oldWireless = wirelessManager
            activeJob = null
            protocolRunner = null
            wirelessManager = null
            lastCleanupLatch = cleanupDone
            oldJob?.cancel()
            _state.update {
                it.copy(
                    running = false,
                    streaming = false,
                    stageCode = AndroidAutoCoreStage.IDLE,
                    statusText = "Idle",
                    detail = "",
                    hotspotSsid = null,
                    hotspotIp = null,
                    wifiDirectFallbackRequired = false,
                    wifiDirectFallbackMessage = null,
                    errorMessage = null
                )
            }
        }
        lifecycleExecutor.execute {
            try {
                runCatching { oldRunner?.close() }
                runCatching { oldWireless?.close() }
                runCatching { oldRunner?.awaitStopped(2_000L) }
                runCatching { oldWireless?.awaitClosed(2_000L) }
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
        attachedSurfaceWidth = width
        attachedSurfaceHeight = height
        protocolRunner?.attachSurface(surface)
    }

    fun detachSurface(surface: Surface) = synchronized(lock) {
        if (attachedSurface === surface) {
            attachedSurface = null
            attachedSurfaceWidth = 0
            attachedSurfaceHeight = 0
            protocolRunner?.attachSurface(null)
        }
    }

    fun detectNativeDisplaySize(): Pair<Int, Int> {
        val wm = appContext.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        if (wm != null) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val bounds = wm.currentWindowMetrics.bounds
                if (bounds.width() > 0 && bounds.height() > 0) {
                    return bounds.width() to bounds.height()
                }
            } else {
                @Suppress("DEPRECATION")
                val metrics = DisplayMetrics()
                @Suppress("DEPRECATION")
                wm.defaultDisplay?.getRealMetrics(metrics)
                if (metrics.widthPixels > 0 && metrics.heightPixels > 0) {
                    return metrics.widthPixels to metrics.heightPixels
                }
            }
        }
        val resMetrics = appContext.resources.displayMetrics
        if (resMetrics.widthPixels > 0 && resMetrics.heightPixels > 0) {
            return resMetrics.widthPixels to resMetrics.heightPixels
        }
        return 1920 to 1080
    }

    private fun resolveDisplayConfig(config: AndroidAutoAdapterConfig): AndroidAutoDisplaySpec {
        val (w, h) = if (attachedSurfaceWidth >= 320 && attachedSurfaceHeight >= 240) {
            attachedSurfaceWidth to attachedSurfaceHeight
        } else {
            detectNativeDisplaySize()
        }
        return AndroidAutoDisplayResolver.resolve(config.resolution, w, h)
    }

    fun dispatchTouch(event: MotionEvent, viewWidth: Int, viewHeight: Int): Boolean =
        protocolRunner?.dispatchTouch(event, viewWidth, viewHeight) ?: false

    fun cancelTouch() {
        protocolRunner?.cancelTouch()
    }

    fun dispatchKeyCode(androidKeyCode: Int, isDown: Boolean): Boolean =
        protocolRunner?.dispatchKeyCode(androidKeyCode, isDown) ?: false

    fun setNightMode(night: Boolean) {
        protocolRunner?.setNightMode(night)
    }

    private fun startWiredUsb(generation: Int, config: AndroidAutoAdapterConfig, initialDevice: UsbDevice?) {
        val usbMgr = appContext.getSystemService(Context.USB_SERVICE) as? UsbManager
            ?: error("Android USB service is unavailable")
        if (generation != generationCounter.get()) return
        updateState(
            running = true,
            streaming = false,
            stageCode = AndroidAutoCoreStage.WAITING_FOR_TRANSPORT,
            statusText = "Waiting for Android Phone (USB)",
            detail = "Connect Android phone via USB",
            errorMessage = null
        )
        val job = scope.launch {
            var target = initialDevice
            while (isActive && generation == generationCounter.get()) {
                val nowMs = SystemClock.elapsedRealtime()
                val accessory = UsbDeviceCompat.usbManager(appContext)?.deviceList?.values
                    ?.firstOrNull { UsbDeviceCompat.isInAccessoryMode(it) }
                if (accessory != null) {
                    if (!usbMgr.hasPermission(accessory)) {
                        if (UsbPermissionThrottle.tryAcquirePrompt(accessory.deviceId)) {
                            lastPermissionPromptAtMs[accessory.deviceId] = nowMs
                            requestUsbPermissionBestEffort(usbMgr, accessory)
                        }
                        delay(300)
                        continue
                    }
                    val conn = StandardUsbProjectionConnection(usbMgr, accessory)
                    if (conn.connect()) {
                        launchRunner(generation, conn, config)
                        break
                    }
                    delay(400)
                }

                val candidate = target ?: usbMgr.deviceList.values.firstOrNull {
                    UsbDeviceCompat.isAndroidDevice(it) && usbMgr.hasPermission(it)
                } ?: usbMgr.deviceList.values.firstOrNull {
                    UsbDeviceCompat.isAndroidDevice(it)
                }
                if (candidate != null && !UsbDeviceCompat.isInAccessoryMode(candidate)) {
                    val lastAttempt = lastAoaSwitchAtMs[candidate.deviceId] ?: 0L
                    if (!usbMgr.hasPermission(candidate)) {
                        if (UsbPermissionThrottle.tryAcquirePrompt(candidate.deviceId)) {
                            lastPermissionPromptAtMs[candidate.deviceId] = nowMs
                            requestUsbPermissionBestEffort(usbMgr, candidate)
                        }
                    } else if (nowMs - lastAttempt >= 2_500L) {
                        lastAoaSwitchAtMs[candidate.deviceId] = nowMs
                        updateState(
                            running = true,
                            streaming = false,
                            stageCode = AndroidAutoCoreStage.USB_AOA_SWITCHING,
                            statusText = "Switching Phone to AOA Mode",
                            detail = UsbDeviceCompat.getUniqueName(candidate),
                            errorMessage = null
                        )
                        UsbAccessoryMode(usbMgr).connectAndSwitch(candidate)
                        target = null
                        delay(250)
                        continue
                    }
                }
                delay(300)
            }
        }
        synchronized(lock) {
            if (generation == generationCounter.get()) {
                activeJob = job
            } else {
                job.cancel()
            }
        }
    }

    private fun startTcpClient(generation: Int, config: AndroidAutoAdapterConfig) {
        if (generation != generationCounter.get()) return
        updateState(
            running = true,
            streaming = false,
            stageCode = AndroidAutoCoreStage.WAITING_FOR_TRANSPORT,
            statusText = "Connecting to Self Mode",
            detail = "${config.targetIp}:${config.targetPort}",
            errorMessage = null
        )
        val job = scope.launch {
            val conn = SocketProjectionConnection(config.targetIp, config.targetPort, appContext)
            if (!conn.connect()) {
                if (generation == generationCounter.get()) {
                    updateState(
                        running = false,
                        streaming = false,
                        stageCode = AndroidAutoCoreStage.FAILED,
                        statusText = "Self Mode Connection Failed",
                        detail = "${config.targetIp}:${config.targetPort}",
                        errorMessage = "Could not connect to ${config.targetIp}:${config.targetPort}"
                    )
                }
                return@launch
            }
            launchRunner(generation, conn, config)
        }
        synchronized(lock) {
            if (generation == generationCounter.get()) {
                activeJob = job
            } else {
                job.cancel()
            }
        }
    }

    fun switchToHotspotFallback() {
        wirelessManager?.switchToHotspotFallback()
    }

    private fun startWirelessNative(generation: Int, config: AndroidAutoAdapterConfig) {
        if (generation != generationCounter.get()) return
        val initialStatus = when (config.hotspotMode) {
            AndroidAutoHotspotMode.WIFI_P2P -> "Connecting via Wi-Fi Direct"
            AndroidAutoHotspotMode.LOCAL_ONLY_HOTSPOT -> "Connecting via Local Hotspot"
            AndroidAutoHotspotMode.MANUAL -> "Waiting for Manual Hotspot"
        }
        updateState(
            running = true,
            streaming = false,
            stageCode = AndroidAutoCoreStage.WAITING_FOR_TRANSPORT,
            statusText = initialStatus,
            detail = if (config.hotspotMode == AndroidAutoHotspotMode.WIFI_P2P) {
                "Waiting for phone connection"
            } else {
                "Bluetooth RFCOMM + Hotspot"
            },
            errorMessage = null
        )
        val mgr = AndroidAutoWirelessManager(
            context = appContext,
            config = config,
            onStatus = { ssid, ip, status ->
                if (generation != generationCounter.get()) return@AndroidAutoWirelessManager
                val cleanDetail = when (config.hotspotMode) {
                    AndroidAutoHotspotMode.MANUAL -> listOfNotNull(ssid, ip).joinToString(" · ")
                    else -> ssid ?: ip.orEmpty()
                }
                _state.update { cur ->
                    cur.copy(
                        hotspotSsid = ssid ?: cur.hotspotSsid,
                        hotspotIp = ip ?: cur.hotspotIp,
                        statusText = status,
                        detail = cleanDetail
                    )
                }
                onStageChanged(AndroidAutoCoreStage.WAITING_FOR_TRANSPORT, status, null)
            },
            onClientConnected = { socket ->
                synchronized(lock) {
                    if (generation != generationCounter.get() || protocolRunner != null) {
                        runCatching { socket.close() }
                        return@synchronized
                    }
                    val conn = SocketProjectionConnection(socket, appContext)
                    launchRunner(generation, conn, activeConfig)
                }
            },
            onError = { err ->
                if (generation == generationCounter.get()) {
                    updateState(
                        running = false,
                        streaming = false,
                        stageCode = AndroidAutoCoreStage.FAILED,
                        statusText = "Wireless AA Setup Error",
                        detail = err,
                        errorMessage = err
                    )
                }
            },
            onWifiDirectFallback = { fallbackMessage ->
                if (generation == generationCounter.get()) {
                    _state.update { cur ->
                        cur.copy(
                            statusText = fallbackMessage,
                            detail = "Local hotspot fallback active",
                            wifiDirectFallbackRequired = true,
                            wifiDirectFallbackMessage = fallbackMessage,
                            errorMessage = null
                        )
                    }
                    onStageChanged(AndroidAutoCoreStage.WAITING_FOR_TRANSPORT, fallbackMessage, null)
                }
            }
        )
        val started = synchronized(lock) {
            if (generation == generationCounter.get()) {
                wirelessManager = mgr
                true
            } else {
                false
            }
        }
        if (started) {
            mgr.start()
        } else {
            runCatching { mgr.close() }
        }
    }

    private fun launchRunner(generation: Int, connection: ProjectionConnection, config: AndroidAutoAdapterConfig) {
        val resolved = resolveDisplayConfig(config)
        resolvedWidth = resolved.width
        resolvedHeight = resolved.height
        _state.update { it.copy(videoWidth = resolved.width, videoHeight = resolved.height) }
        val runner = AndroidAutoProtocolRunner(
            context = appContext,
            connection = connection,
            config = config,
            resolvedDisplay = resolved,
            mediaPcmFilterFactory = mediaPcmFilterFactory,
            onStage = { stage, status, detail ->
                if (generation != generationCounter.get()) return@AndroidAutoProtocolRunner
                updateState(
                    running = true,
                    streaming = stage == AndroidAutoCoreStage.STREAMING,
                    stageCode = stage,
                    statusText = status,
                    detail = detail,
                    errorMessage = null
                )
            },
            onVideoDimensions = { w, h ->
                if (generation == generationCounter.get()) {
                    _state.update { it.copy(videoWidth = w, videoHeight = h) }
                }
            },
            onOemExitRequested = {
                if (generation == generationCounter.get()) {
                    onOemHomeRequested()
                }
            },
            onDisconnected = { reason ->
                if (generation != generationCounter.get()) return@AndroidAutoProtocolRunner
                val wirelessToClose: AndroidAutoWirelessManager?
                synchronized(lock) {
                    protocolRunner = null
                    if (reason != null && wirelessManager != null) {
                        wirelessToClose = wirelessManager
                        wirelessManager = null
                    } else {
                        wirelessToClose = null
                    }
                }
                if (wirelessToClose != null) {
                    lifecycleExecutor.execute {
                        runCatching { wirelessToClose.close() }
                        runCatching { wirelessToClose.awaitClosed(1_500L) }
                    }
                }
                if (reason != null) {
                    updateState(
                        running = false,
                        streaming = false,
                        stageCode = AndroidAutoCoreStage.FAILED,
                        statusText = "Android Auto Disconnected",
                        detail = reason,
                        errorMessage = reason
                    )
                } else {
                    wirelessManager?.reopenForNextSession()
                    updateState(
                        running = wirelessManager != null,
                        streaming = false,
                        stageCode = if (wirelessManager != null) AndroidAutoCoreStage.WAITING_FOR_TRANSPORT else AndroidAutoCoreStage.IDLE,
                        statusText = if (wirelessManager != null) "Waiting for Android Phone" else "Idle",
                        detail = "",
                        errorMessage = null
                    )
                }
            }
        )
        val shouldStart = synchronized(lock) {
            if (generation == generationCounter.get()) {
                protocolRunner = runner
                true
            } else {
                false
            }
        }
        if (shouldStart) {
            runner.start(attachedSurface)
        } else {
            runCatching { runner.close() }
        }
    }

    private fun requestUsbPermissionBestEffort(usbMgr: UsbManager, device: UsbDevice) {
        val intent = Intent("${appContext.packageName}.USB_PERMISSION")
            .setClassName(appContext, "com.opendrive.usb.UsbPermissionReceiver")
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        runCatching {
            val pi = PendingIntent.getBroadcast(appContext, device.deviceId, intent, flags)
            usbMgr.requestPermission(device, pi)
        }
    }

    private fun updateState(
        running: Boolean,
        streaming: Boolean,
        stageCode: Int,
        statusText: String,
        detail: String,
        errorMessage: String?
    ) {
        _state.update { cur ->
            val keepVideoSize = stageCode == AndroidAutoCoreStage.STREAMING || streaming
            cur.copy(
                running = running,
                streaming = streaming,
                stageCode = stageCode,
                statusText = statusText,
                detail = detail,
                videoWidth = if (keepVideoSize && cur.videoWidth > 0) cur.videoWidth else resolvedWidth,
                videoHeight = if (keepVideoSize && cur.videoHeight > 0) cur.videoHeight else resolvedHeight,
                errorMessage = errorMessage
            )
        }
        onStageChanged(stageCode, detail, errorMessage)
    }

    private companion object {
        const val USB_PERMISSION_COOLDOWN_MS = 15_000L
    }
}
