package com.opendrive.androidauto

import android.content.Context
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.view.MotionEvent
import android.view.Surface
import com.andrerinas.openheadunit.connection.projection.ProjectionConnection
import com.andrerinas.openheadunit.connection.projection.SocketProjectionConnection
import com.andrerinas.openheadunit.connection.projection.StandardUsbProjectionConnection
import com.andrerinas.openheadunit.connection.usb.UsbAccessoryMode
import com.andrerinas.openheadunit.connection.usb.UsbDeviceCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * OpenDrive adapter boundary over open-headunit's Android Auto stack.
 */
class AndroidAutoSessionAdapter(
    context: Context,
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
    private var wirelessManager: AndroidAutoWirelessManager? = null
    private var protocolRunner: AndroidAutoProtocolRunner? = null
    private var attachedSurface: Surface? = null
    private var activeConfig: AndroidAutoAdapterConfig = AndroidAutoAdapterConfig()

    fun start(config: AndroidAutoAdapterConfig, usbDevice: UsbDevice? = null): Result<Unit> {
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
            oldRunner?.close()
            oldWireless?.close()
            updateState(
                running = true,
                streaming = false,
                stageCode = AndroidAutoCoreStage.WAITING_FOR_TRANSPORT,
                statusText = if (oldRunner != null || oldWireless != null) {
                    "Reconnecting Android Auto..."
                } else {
                    "Starting Android Auto..."
                },
                detail = config.transport.name,
                errorMessage = null
            )
        }

        lifecycleExecutor.execute {
            runCatching { oldRunner?.awaitStopped(2_000L) }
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
        synchronized(lock) {
            generationCounter.incrementAndGet()
            oldJob = activeJob
            oldRunner = protocolRunner
            oldWireless = wirelessManager
            activeJob = null
            protocolRunner = null
            wirelessManager = null
            oldJob?.cancel()
            oldRunner?.close()
            oldWireless?.close()
            updateState(
                running = false,
                streaming = false,
                stageCode = AndroidAutoCoreStage.IDLE,
                statusText = "Idle",
                detail = "",
                errorMessage = null
            )
        }
        lifecycleExecutor.execute {
            runCatching { oldRunner?.awaitStopped(2_000L) }
        }
    }

    fun attachSurface(surface: Surface, width: Int, height: Int) = synchronized(lock) {
        attachedSurface = surface
        protocolRunner?.attachSurface(surface)
    }

    fun detachSurface(surface: Surface) = synchronized(lock) {
        if (attachedSurface === surface) {
            attachedSurface = null
            protocolRunner?.attachSurface(null)
        }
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
                val accessory = UsbDeviceCompat.usbManager(appContext)?.deviceList?.values
                    ?.firstOrNull { UsbDeviceCompat.isInAccessoryMode(it) && usbMgr.hasPermission(it) }
                if (accessory != null) {
                    val conn = StandardUsbProjectionConnection(usbMgr, accessory)
                    if (conn.connect()) {
                        launchRunner(generation, conn, config)
                        break
                    }
                }

                val candidate = target ?: usbMgr.deviceList.values.firstOrNull {
                    UsbDeviceCompat.isAndroidDevice(it) && usbMgr.hasPermission(it)
                }
                if (candidate != null && !UsbDeviceCompat.isInAccessoryMode(candidate) && usbMgr.hasPermission(candidate)) {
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
                }
                delay(750)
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
            statusText = "Connecting to Headunit Server",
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
                        statusText = "Headunit Server Connection Failed",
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

    private fun startWirelessNative(generation: Int, config: AndroidAutoAdapterConfig) {
        if (generation != generationCounter.get()) return
        updateState(
            running = true,
            streaming = false,
            stageCode = AndroidAutoCoreStage.WAITING_FOR_TRANSPORT,
            statusText = "Starting Wireless Android Auto",
            detail = "Bluetooth RFCOMM + Wi-Fi Direct / Hotspot",
            errorMessage = null
        )
        val mgr = AndroidAutoWirelessManager(
            context = appContext,
            config = config,
            onStatus = { ssid, ip, status ->
                if (generation != generationCounter.get()) return@AndroidAutoWirelessManager
                _state.value = _state.value.copy(
                    hotspotSsid = ssid ?: _state.value.hotspotSsid,
                    hotspotIp = ip ?: _state.value.hotspotIp,
                    statusText = status,
                    detail = listOfNotNull(ssid, ip).joinToString(" · ")
                )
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
        val runner = AndroidAutoProtocolRunner(
            context = appContext,
            connection = connection,
            config = config,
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
                    _state.value = _state.value.copy(videoWidth = w, videoHeight = h)
                }
            },
            onDisconnected = { reason ->
                if (generation != generationCounter.get()) return@AndroidAutoProtocolRunner
                synchronized(lock) {
                    protocolRunner = null
                }
                if (reason != null) {
                    updateState(
                        running = wirelessManager != null,
                        streaming = false,
                        stageCode = AndroidAutoCoreStage.FAILED,
                        statusText = "Android Auto Disconnected",
                        detail = reason,
                        errorMessage = reason
                    )
                } else {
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

    private fun updateState(
        running: Boolean,
        streaming: Boolean,
        stageCode: Int,
        statusText: String,
        detail: String,
        errorMessage: String?
    ) {
        _state.value = _state.value.copy(
            running = running,
            streaming = streaming,
            stageCode = stageCode,
            statusText = statusText,
            detail = detail,
            videoWidth = activeConfig.resolution.width,
            videoHeight = activeConfig.resolution.height,
            errorMessage = errorMessage
        )
        onStageChanged(stageCode, detail, errorMessage)
    }
}
