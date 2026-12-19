package com.opendrive.androidauto

import android.content.Context
import android.media.AudioManager
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import com.andrerinas.openheadunit.aap.AapMessage
import com.andrerinas.openheadunit.aap.AapSessionCodec
import com.andrerinas.openheadunit.aap.AapSslContext
import com.andrerinas.openheadunit.aap.HandshakeFailure
import com.andrerinas.openheadunit.aap.protocol.Channel
import com.andrerinas.openheadunit.aap.protocol.MicCaptureFormat
import com.andrerinas.openheadunit.aap.protocol.messages.DrivingStatusEvent
import com.andrerinas.openheadunit.aap.protocol.messages.KeyCodeEvent
import com.andrerinas.openheadunit.aap.protocol.messages.MediaAck
import com.andrerinas.openheadunit.aap.protocol.messages.Messages
import com.andrerinas.openheadunit.aap.protocol.messages.MicrophoneResponse
import com.andrerinas.openheadunit.aap.protocol.messages.NightModeEvent
import com.andrerinas.openheadunit.aap.protocol.messages.TouchEvent
import com.andrerinas.openheadunit.aap.protocol.messages.VideoFocusEvent
import com.andrerinas.openheadunit.aap.protocol.proto.Bluetooth
import com.andrerinas.openheadunit.aap.protocol.proto.Common
import com.andrerinas.openheadunit.aap.protocol.proto.Control
import com.andrerinas.openheadunit.aap.protocol.proto.Input
import com.andrerinas.openheadunit.aap.protocol.proto.Media
import com.andrerinas.openheadunit.aap.protocol.proto.Sensors
import com.andrerinas.openheadunit.connection.projection.ProjectionConnection
import com.andrerinas.openheadunit.utils.AppLog
import java.io.Closeable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.roundToInt

/**
 * Runs a complete Android Auto Protocol (AAP) session over a connected [ProjectionConnection]
 * (USB AOA or Wi-Fi TCP socket).
 */
class AndroidAutoProtocolRunner(
    private val context: Context,
    private val connection: ProjectionConnection,
    private val config: AndroidAutoAdapterConfig,
    private val resolvedDisplay: AndroidAutoDisplaySpec = AndroidAutoDisplayResolver.resolve(config.resolution, 1920, 1080),
    private val mediaPcmFilterFactory: (() -> ((ByteArray, Int, Int, Int, Int) -> Unit))? = null,
    private val onStage: (stageCode: Int, statusText: String, detail: String) -> Unit,
    private val onVideoDimensions: (width: Int, height: Int) -> Unit,
    private val onDisconnected: (reason: String?) -> Unit,
    private val onOemExitRequested: () -> Unit = {}
) : Closeable {

    private data class AdvertisedVideoSpec(
        val width: Int,
        val height: Int,
        val fps: Int,
        val codecResolution: Control.Service.MediaSinkService.VideoConfiguration.VideoCodecResolutionType,
        val frameRate: Control.Service.MediaSinkService.VideoConfiguration.VideoFrameRateType,
        val densityDpi: Int
    )

    private val advertisedVideoSpecs: List<AdvertisedVideoSpec> by lazy {
        buildAdvertisedVideoSpecs()
    }

    private val sendLock = Any()
    private val running = AtomicBoolean(false)
    private val closedByCaller = AtomicBoolean(false)
    @Volatile private var peerStopReason: String? = null
    @Volatile private var peerUserExit = false
    private val mediaSessionIds = ConcurrentHashMap<Int, Int>()
    private val loggedAudioChannels = ConcurrentHashMap.newKeySet<Int>()
    private val micSessionCounter = AtomicInteger(1)
    private val keyframeResetInFlight = AtomicBoolean(false)
    @Volatile private var activeMicSessionId: Int = 0
    @Volatile private var nightModeEnabled: Boolean = config.nightMode

    private val loopbackTcp = AndroidAutoAudioFraming.isLoopbackTcp(config.transport, config.targetIp)
    private val audioPipeline = AndroidAutoAudioPipeline(
        context = context,
        focusEnabled = AndroidAutoAudioFraming.shouldRequestOsAudioFocus(
            audioFocusEnabled = config.audioFocusEnabled,
            transport = config.transport,
            targetIp = config.targetIp
        ),
        bypassSameDeviceLoopbackMix = loopbackTcp,
        mediaPcmFilterFactory = mediaPcmFilterFactory
    )
    private val videoRenderer = AndroidAutoVideoRenderer(
        onDimensionsChanged = onVideoDimensions,
        onRequestKeyframe = {
            if (running.get() && keyframeResetInFlight.compareAndSet(false, true)) {
                enqueueSend(VideoFocusEvent(gain = false, unsolicited = true, channel = Channel.ID_VID))
                val posted = sendHandler?.postDelayed({
                    try {
                        if (running.get()) {
                            enqueueSend(VideoFocusEvent(gain = true, unsolicited = true, channel = Channel.ID_VID))
                        }
                    } finally {
                        keyframeResetInFlight.set(false)
                    }
                }, 60L) ?: false
                if (!posted) {
                    keyframeResetInFlight.set(false)
                    enqueueSend(VideoFocusEvent(gain = true, unsolicited = true, channel = Channel.ID_VID))
                }
            }
        }
    )

    private var sendThread: HandlerThread? = null
    private var sendHandler: Handler? = null
    private var pollThread: Thread? = null
    private var codec: AapSessionCodec? = null
    @Volatile private var lastPointer: Triple<Int, Int, Int>? = null

    private val keepaliveRunnable = object : Runnable {
        override fun run() {
            if (!running.get()) return
            val ping = Control.PingRequest.newBuilder()
                .setTimestamp(SystemClock.elapsedRealtime())
                .build()
            enqueueSend(AapMessage(Channel.ID_CTR, Control.ControlMsgType.MESSAGE_PING_REQUEST_VALUE, ping))
            sendHandler?.postDelayed(this, 5_000L)
        }
    }

    fun start(surface: Surface?) {
        if (!running.compareAndSet(false, true)) return
        closedByCaller.set(false)
        peerStopReason = null
        videoRenderer.setSurface(surface)
        videoRenderer.start(config.codec, resolvedDisplay.width, resolvedDisplay.height)

        val sThread = HandlerThread("OpenDrive-AA-Send").apply { start() }
        sendThread = sThread
        sendHandler = Handler(sThread.looper)

        pollThread = Thread({
            runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DISPLAY) }
            runSessionLoop()
        }, "OpenDrive-AA-Poll").apply {
            isDaemon = true
            start()
        }
    }

    fun attachSurface(surface: Surface?) {
        videoRenderer.setSurface(surface)
    }

    fun dispatchTouch(event: MotionEvent, viewWidth: Int, viewHeight: Int): Boolean {
        if (!running.get() || viewWidth <= 0 || viewHeight <= 0) return false
        if (event.actionMasked == MotionEvent.ACTION_CANCEL) {
            cancelTouch()
            return true
        }
        val action = TouchEvent.motionEventToAction(event) ?: return false
        val pointerData = (0 until event.pointerCount).map { idx ->
            val x = ((event.getX(idx) / viewWidth.toFloat()) * resolvedDisplay.width)
                .roundToInt()
                .coerceIn(0, resolvedDisplay.width)
            val y = ((event.getY(idx) / viewHeight.toFloat()) * resolvedDisplay.height)
                .roundToInt()
                .coerceIn(0, resolvedDisplay.height)
            Triple(event.getPointerId(idx), x, y)
        }
        if (pointerData.isEmpty()) return false
        lastPointer = pointerData.first()
        return enqueueSend(TouchEvent(SystemClock.uptimeMillis(), action, event.actionIndex, pointerData))
    }

    fun cancelTouch() {
        val ptr = lastPointer ?: return
        lastPointer = null
        if (!running.get()) return
        enqueueSend(
            TouchEvent(
                SystemClock.uptimeMillis(),
                Input.TouchEvent.PointerAction.TOUCH_ACTION_UP,
                0,
                listOf(ptr)
            )
        )
    }

    fun dispatchKeyCode(androidKeyCode: Int, isDown: Boolean): Boolean {
        if (!running.get()) return false
        return enqueueSend(KeyCodeEvent(SystemClock.uptimeMillis(), androidKeyCode, isDown))
    }

    fun setNightMode(night: Boolean) {
        nightModeEnabled = night
        if (running.get()) {
            enqueueSend(NightModeEvent(night))
        }
    }

    override fun close() {
        closedByCaller.set(true)
        if (!running.get()) return
        val byeBye = AapMessage(
            Channel.ID_CTR,
            Control.ControlMsgType.MESSAGE_BYEBYE_REQUEST_VALUE,
            Control.ByeByeRequest.newBuilder()
                .setReason(Control.ByeByeReason.USER_SELECTION)
                .build()
        )
        val activeCodec = codec
        val activeHandler = sendHandler
        if (activeHandler != null && activeCodec != null && connection.isConnected) {
            val sentLatch = java.util.concurrent.CountDownLatch(1)
            val posted = synchronized(sendLock) {
                val h = sendHandler
                h != null && h.post {
                    runCatching { activeCodec.send(byeBye) }
                    sentLatch.countDown()
                }
            }
            if (posted) {
                runCatching { sentLatch.await(80L, java.util.concurrent.TimeUnit.MILLISECONDS) }
            }
        }
        if (!running.compareAndSet(true, false)) return
        synchronized(sendLock) {
            sendHandler?.removeCallbacksAndMessages(null)
            sendThread?.quitSafely()
            sendThread = null
            sendHandler = null
        }
        codec?.retire()
        connection.disconnect()
        audioPipeline.stopAll()
        videoRenderer.stop()
    }

    fun awaitStopped(timeoutMillis: Long) {
        val thread = pollThread ?: return
        runCatching { thread.join(timeoutMillis) }
    }

    private fun runSessionLoop() {
        var disconnectReason: String? = null
        try {
            onStage(AndroidAutoCoreStage.VERSION_NEGOTIATION, "GAL Version Negotiation", "Negotiating AAP version")
            val sslKey = sslCacheKey(config.clientCertUri, config.clientKeyUri)
            val ssl = getOrCreateSslSession(context, sslKey, config.clientCertUri, config.clientKeyUri)
            val sessionCodec = AapSessionCodec(connection, ssl, onPeerClose = {
                peerStopReason = "Peer closed encrypted channel"
                AppLog.i("AndroidAutoProtocolRunner: peer closed TLS session")
                running.set(false)
            })
            codec = sessionCodec

            val version = sessionCodec.performHandshake(
                major = 1,
                minor = 6,
                isRetired = { !running.get() },
                onTlsStarted = {
                    onStage(AndroidAutoCoreStage.TLS_HANDSHAKE, "AAP TLS Handshake", "Establishing encrypted channel")
                }
            )
            if (version == null) {
                if (sessionCodec.lastFailure == HandshakeFailure.SSL) {
                    invalidateSslSession(sslKey)
                }
                disconnectReason = buildHandshakeFailureMessage(sessionCodec.lastFailure, sessionCodec.lastErrorDetail)
                AppLog.w("AndroidAutoProtocolRunner: $disconnectReason")
                return
            }

            onStage(
                AndroidAutoCoreStage.SERVICE_DISCOVERY,
                "Service Discovery",
                "GAL ${version.major}.${version.minor} connected"
            )
            sendHandler?.postDelayed(keepaliveRunnable, 5_000L)

            while (running.get() && connection.isConnected) {
                val ok = sessionCodec.pollMessages(::handleDecodedMessage)
                if (!ok) {
                    if (running.get()) {
                        disconnectReason = "Transport closed"
                    }
                    break
                }
            }
        } catch (e: Exception) {
            if (running.get()) {
                AppLog.e("AndroidAutoProtocolRunner: session error", e)
                disconnectReason = e.message ?: "AAP session failure"
            }
        } finally {
            running.set(false)
            sendHandler?.removeCallbacksAndMessages(null)
            codec?.retire()
            connection.disconnect()
            audioPipeline.stopAll()
            videoRenderer.stop()
            sendThread?.quitSafely()
            val cleanExit = closedByCaller.get() || peerUserExit
            onDisconnected(if (cleanExit) null else (disconnectReason ?: peerStopReason))
            AppLog.i(
                "AndroidAutoProtocolRunner: session ended (reason=${when {
                    closedByCaller.get() -> "caller_stop"
                    peerUserExit -> "peer_user_exit"
                    else -> disconnectReason ?: peerStopReason ?: "unknown"
                }})"
            )
        }
    }

    private fun handleDecodedMessage(msg: AapSessionCodec.DecodedMessage) {
        when (msg.channel) {
            Channel.ID_CTR -> handleControlMessage(msg)
            Channel.ID_VID -> handleVideoChannel(msg)
            Channel.ID_AUD, Channel.ID_AU1, Channel.ID_AU2 -> handleAudioChannel(msg)
            Channel.ID_MIC -> handleMicChannel(msg)
            Channel.ID_INP -> handleInputChannel(msg)
            Channel.ID_SEN -> handleSensorChannel(msg)
            Channel.ID_BTH -> handleBluetoothChannel(msg)
            else -> handleGenericChannelOpenOrControl(msg)
        }
    }

    private fun handleGenericChannelOpenOrControl(msg: AapSessionCodec.DecodedMessage) {
        if (msg.type == Control.ControlMsgType.MESSAGE_CHANNEL_OPEN_REQUEST_VALUE) {
            sendChannelOpenResponse(msg.channel)
        }
    }

    private fun handleControlMessage(msg: AapSessionCodec.DecodedMessage) {
        when (msg.type) {
            Control.ControlMsgType.MESSAGE_SERVICE_DISCOVERY_REQUEST_VALUE -> {
                val req = runCatching { msg.parse(Control.ServiceDiscoveryRequest.newBuilder()).build() }.getOrNull() ?: return
                AppLog.i("AndroidAutoProtocolRunner: ServiceDiscoveryRequest from ${req.phoneName}")
                onStage(AndroidAutoCoreStage.CHANNEL_SETUP, "Opening AAP Channels", req.phoneName)
                enqueueSend(
                    AapMessage(
                        Channel.ID_CTR,
                        Control.ControlMsgType.MESSAGE_SERVICE_DISCOVERY_RESPONSE_VALUE,
                        buildServiceDiscoveryResponse()
                    )
                )
            }
            Control.ControlMsgType.MESSAGE_CHANNEL_OPEN_REQUEST_VALUE -> {
                val openReq = runCatching { msg.parse(Control.ChannelOpenRequest.newBuilder()).build() }.getOrNull() ?: return
                sendChannelOpenResponse(openReq.serviceId)
            }
            Control.ControlMsgType.MESSAGE_PING_REQUEST_VALUE -> {
                val ping = runCatching { msg.parse(Control.PingRequest.newBuilder()).build() }.getOrNull() ?: return
                val resp = Control.PingResponse.newBuilder().setTimestamp(ping.timestamp).build()
                enqueueSend(AapMessage(Channel.ID_CTR, Control.ControlMsgType.MESSAGE_PING_RESPONSE_VALUE, resp))
            }
            Control.ControlMsgType.MESSAGE_AUDIO_FOCUS_REQUEST_VALUE -> {
                val req = runCatching { msg.parse(Control.AudioFocusRequestNotification.newBuilder()).build() }.getOrNull() ?: return
                val state = when (req.request) {
                    Control.AudioFocusRequestNotification.AudioFocusRequestType.RELEASE ->
                        Control.AudioFocusNotification.AudioFocusStateType.STATE_LOSS
                    Control.AudioFocusRequestNotification.AudioFocusRequestType.GAIN_TRANSIENT ->
                        Control.AudioFocusNotification.AudioFocusStateType.STATE_GAIN_TRANSIENT
                    Control.AudioFocusRequestNotification.AudioFocusRequestType.GAIN_TRANSIENT_MAY_DUCK ->
                        Control.AudioFocusNotification.AudioFocusStateType.STATE_GAIN_TRANSIENT_GUIDANCE_ONLY
                    else -> Control.AudioFocusNotification.AudioFocusStateType.STATE_GAIN
                }
                when (state) {
                    Control.AudioFocusNotification.AudioFocusStateType.STATE_LOSS ->
                        audioPipeline.abandonAudioFocus()
                    Control.AudioFocusNotification.AudioFocusStateType.STATE_GAIN_TRANSIENT ->
                        audioPipeline.requestAudioFocus(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                    Control.AudioFocusNotification.AudioFocusStateType.STATE_GAIN_TRANSIENT_GUIDANCE_ONLY ->
                        audioPipeline.requestAudioFocus(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                    else -> audioPipeline.requestAudioFocus(AudioManager.AUDIOFOCUS_GAIN)
                }
                val notif = Control.AudioFocusNotification.newBuilder()
                    .setFocusState(state)
                    .setUnsolicited(false)
                    .build()
                AppLog.i("AndroidAutoProtocolRunner: AudioFocusRequest=${req.request} -> $state")
                enqueueSend(
                    AapMessage(
                        Channel.ID_CTR,
                        Control.ControlMsgType.MESSAGE_AUDIO_FOCUS_NOTIFICATION_VALUE,
                        notif
                    )
                )
            }
            Control.ControlMsgType.MESSAGE_NAV_FOCUS_REQUEST_VALUE -> {
                val notif = Control.NavFocusNotification.newBuilder()
                    .setFocusType(Control.NavFocusType.NAV_FOCUS_PROJECTED)
                    .build()
                enqueueSend(
                    AapMessage(
                        Channel.ID_CTR,
                        Control.ControlMsgType.MESSAGE_NAV_FOCUS_NOTIFICATION_VALUE,
                        notif
                    )
                )
            }
            Control.ControlMsgType.MESSAGE_BYEBYE_REQUEST_VALUE -> {
                val req = runCatching { msg.parse(Control.ByeByeRequest.newBuilder()).build() }.getOrNull()
                val reasonName = req?.reason?.name ?: "UNKNOWN"
                AppLog.i("AndroidAutoProtocolRunner: ByeByeRequest ($reasonName)")
                if (req?.reason == Control.ByeByeReason.USER_SELECTION) {
                    peerUserExit = true
                    peerStopReason = null
                    runCatching { onOemExitRequested() }
                } else {
                    peerStopReason = "Android Auto ended session ($reasonName)"
                }
                val resp = Control.ByeByeResponse.newBuilder().build()
                enqueueSend(AapMessage(Channel.ID_CTR, Control.ControlMsgType.MESSAGE_BYEBYE_RESPONSE_VALUE, resp))
                sendHandler?.post { running.set(false) } ?: running.set(false)
            }
        }
    }

    private fun handleVideoChannel(msg: AapSessionCodec.DecodedMessage) {
        when (msg.type) {
            Control.ControlMsgType.MESSAGE_CHANNEL_OPEN_REQUEST_VALUE -> sendChannelOpenResponse(Channel.ID_VID)
            Media.MsgType.MEDIA_MESSAGE_SETUP_VALUE -> {
                val cfg = Media.Config.newBuilder()
                    .setStatus(Media.Config.ConfigStatus.STATUS_READY)
                    .setMaxUnacked(if (connection.type == ProjectionConnection.Type.WIFI) 6 else 4)
                    .addAllConfigurationIndices(advertisedVideoSpecs.indices)
                    .build()
                enqueueSend(AapMessage(Channel.ID_VID, Media.MsgType.MEDIA_MESSAGE_CONFIG_VALUE, cfg))
                enqueueSend(VideoFocusEvent(gain = true, unsolicited = true, channel = Channel.ID_VID))
            }
            Media.MsgType.MEDIA_MESSAGE_START_VALUE -> {
                val start = runCatching { msg.parse(Media.Start.newBuilder()).build() }.getOrNull() ?: return
                mediaSessionIds[Channel.ID_VID] = start.sessionId
                val chosenIndex = if (start.hasConfigurationIndex()) start.configurationIndex else 0
                val chosen = advertisedVideoSpecs.getOrNull(chosenIndex) ?: advertisedVideoSpecs.first()
                onVideoDimensions(chosen.width, chosen.height)
                onStage(
                    AndroidAutoCoreStage.STREAMING,
                    "Android Auto Active",
                    "${chosen.width}x${chosen.height}@${chosen.fps}"
                )
            }
            Media.MsgType.MEDIA_MESSAGE_STOP_VALUE -> {
                mediaSessionIds.remove(Channel.ID_VID)
            }
            Media.MsgType.MEDIA_MESSAGE_CODEC_CONFIG_VALUE -> {
                videoRenderer.submitFragment(msg.flags, isCodecConfig = true, msg.data, msg.dataOffset, msg.size)
            }
            Media.MsgType.MEDIA_MESSAGE_DATA_VALUE -> {
                videoRenderer.submitFragment(msg.flags, isCodecConfig = false, msg.data, msg.dataOffset, msg.size)
                val sid = mediaSessionIds[Channel.ID_VID]
                if (sid != null && (msg.flags and 0x02) != 0) {
                    enqueueSend(MediaAck(Channel.ID_VID, sid))
                }
            }
            Media.MsgType.MEDIA_MESSAGE_VIDEO_FOCUS_REQUEST_VALUE -> {
                val req = runCatching { msg.parse(Media.VideoFocusRequestNotification.newBuilder()).build() }.getOrNull() ?: return
                val gain = req.mode != Media.VideoFocusMode.VIDEO_FOCUS_NATIVE
                AppLog.i("AndroidAutoProtocolRunner: VideoFocusRequest mode=${req.mode} gain=$gain")
                enqueueSend(VideoFocusEvent(gain = gain, unsolicited = false, channel = Channel.ID_VID))
            }
        }
    }

    private fun handleAudioChannel(msg: AapSessionCodec.DecodedMessage) {
        when (msg.type) {
            Control.ControlMsgType.MESSAGE_CHANNEL_OPEN_REQUEST_VALUE -> sendChannelOpenResponse(msg.channel)
            Media.MsgType.MEDIA_MESSAGE_SETUP_VALUE -> {
                AppLog.i("AndroidAutoProtocolRunner: audio SETUP ch=${msg.channel}")
                val cfg = Media.Config.newBuilder()
                    .setStatus(Media.Config.ConfigStatus.STATUS_READY)
                    .setMaxUnacked(16)
                    .addConfigurationIndices(0)
                    .build()
                enqueueSend(AapMessage(msg.channel, Media.MsgType.MEDIA_MESSAGE_CONFIG_VALUE, cfg))
            }
            Media.MsgType.MEDIA_MESSAGE_START_VALUE -> {
                val start = msg.parse(Media.Start.newBuilder()).build()
                mediaSessionIds[msg.channel] = start.sessionId
                AppLog.i("AndroidAutoProtocolRunner: audio START ch=${msg.channel} sid=${start.sessionId}")
                audioPipeline.startTrack(msg.channel)
                if (msg.channel == Channel.ID_AUD) {
                    audioPipeline.requestAudioFocus(AudioManager.AUDIOFOCUS_GAIN)
                }
            }
            Media.MsgType.MEDIA_MESSAGE_STOP_VALUE -> {
                AppLog.i("AndroidAutoProtocolRunner: audio STOP ch=${msg.channel}")
                mediaSessionIds.remove(msg.channel)
                loggedAudioChannels.remove(msg.channel)
                audioPipeline.stopTrack(msg.channel)
                if (msg.channel == Channel.ID_AUD) {
                    audioPipeline.abandonAudioFocus()
                }
            }
            Media.MsgType.MEDIA_MESSAGE_DATA_VALUE,
            Media.MsgType.MEDIA_MESSAGE_CODEC_CONFIG_VALUE -> {
                val slice = AndroidAutoAudioFraming.extractPcmSlice(msg.type, msg.dataOffset, msg.size)
                if (slice != null) {
                    if (loggedAudioChannels.add(msg.channel)) {
                        AppLog.i(
                            "AndroidAutoProtocolRunner: receiving audio PCM ch=${msg.channel} type=${msg.type} bytes=${slice.second}"
                        )
                    }
                    audioPipeline.writePcm(msg.channel, msg.data, slice.first, slice.second)
                }
                val sid = mediaSessionIds[msg.channel]
                if (sid != null) {
                    enqueueSend(MediaAck(msg.channel, sid))
                }
            }
            else -> AppLog.w("AndroidAutoProtocolRunner: unhandled audio msg ch=${msg.channel} type=${msg.type}")
        }
    }

    private fun handleMicChannel(msg: AapSessionCodec.DecodedMessage) {
        when (msg.type) {
            Control.ControlMsgType.MESSAGE_CHANNEL_OPEN_REQUEST_VALUE -> sendChannelOpenResponse(Channel.ID_MIC)
            Media.MsgType.MEDIA_MESSAGE_SETUP_VALUE -> {
                val cfg = Media.Config.newBuilder()
                    .setStatus(Media.Config.ConfigStatus.STATUS_READY)
                    .setMaxUnacked(4)
                    .addConfigurationIndices(0)
                    .build()
                enqueueSend(AapMessage(Channel.ID_MIC, Media.MsgType.MEDIA_MESSAGE_CONFIG_VALUE, cfg))
            }
            Media.MsgType.MEDIA_MESSAGE_MICROPHONE_REQUEST_VALUE -> {
                val req = runCatching { msg.parse(Media.MicrophoneRequest.newBuilder()).build() }.getOrNull() ?: return
                if (req.open && config.microphoneEnabled) {
                    val sid = micSessionCounter.getAndIncrement()
                    val started = audioPipeline.startMicrophone { tsUs, pcm, len ->
                        val payload = ByteArray(8 + len)
                        for (i in 0 until 8) {
                            payload[i] = ((tsUs ushr ((7 - i) * 8)) and 0xFF).toByte()
                        }
                        pcm.copyInto(payload, 8, 0, len)
                        val frame = Messages.createRawMessage(
                            Channel.ID_MIC,
                            0x0b,
                            Media.MsgType.MEDIA_MESSAGE_DATA_VALUE,
                            payload
                        )
                        enqueueSend(
                            AapMessage(
                                Channel.ID_MIC,
                                0x0b,
                                Media.MsgType.MEDIA_MESSAGE_DATA_VALUE,
                                6,
                                frame.size,
                                frame
                            )
                        )
                    }
                    if (started) {
                        activeMicSessionId = sid
                        enqueueSend(MicrophoneResponse(Common.MessageStatus.STATUS_SUCCESS_VALUE, sid))
                    } else {
                        enqueueSend(MicrophoneResponse(Common.MessageStatus.STATUS_INTERNAL_ERROR_VALUE, 0))
                    }
                } else {
                    val sid = activeMicSessionId
                    activeMicSessionId = 0
                    audioPipeline.stopMicrophone()
                    enqueueSend(MicrophoneResponse(Common.MessageStatus.STATUS_SUCCESS_VALUE, sid))
                }
            }
        }
    }

    private fun handleInputChannel(msg: AapSessionCodec.DecodedMessage) {
        when (msg.type) {
            Control.ControlMsgType.MESSAGE_CHANNEL_OPEN_REQUEST_VALUE -> sendChannelOpenResponse(Channel.ID_INP)
            Input.MsgType.BINDINGREQUEST_VALUE -> {
                val resp = Input.BindingResponse.newBuilder()
                    .setStatus(Common.MessageStatus.STATUS_SUCCESS)
                    .build()
                enqueueSend(AapMessage(Channel.ID_INP, Input.MsgType.BINDINGRESPONSE_VALUE, resp))
            }
        }
    }

    private fun handleSensorChannel(msg: AapSessionCodec.DecodedMessage) {
        when (msg.type) {
            Control.ControlMsgType.MESSAGE_CHANNEL_OPEN_REQUEST_VALUE -> sendChannelOpenResponse(Channel.ID_SEN)
            Sensors.SensorsMsgType.SENSOR_STARTREQUEST_VALUE -> {
                val req = runCatching { msg.parse(Sensors.SensorRequest.newBuilder()).build() }.getOrNull() ?: return
                val resp = Sensors.SensorResponse.newBuilder()
                    .setStatus(Common.MessageStatus.STATUS_SUCCESS)
                    .build()
                enqueueSend(AapMessage(Channel.ID_SEN, Sensors.SensorsMsgType.SENSOR_STARTRESPONSE_VALUE, resp))
                when (req.type) {
                    Sensors.SensorType.DRIVING_STATUS ->
                        enqueueSend(DrivingStatusEvent(Sensors.SensorBatch.DrivingStatusData.Status.UNRESTRICTED))
                    Sensors.SensorType.NIGHT ->
                        enqueueSend(NightModeEvent(nightModeEnabled))
                    else -> Unit
                }
            }
        }
    }

    private fun handleBluetoothChannel(msg: AapSessionCodec.DecodedMessage) {
        when (msg.type) {
            Control.ControlMsgType.MESSAGE_CHANNEL_OPEN_REQUEST_VALUE -> sendChannelOpenResponse(Channel.ID_BTH)
            0x8001 -> {
                val resp = Bluetooth.BluetoothPairingResponse.newBuilder()
                    .setStatus(Common.MessageStatus.STATUS_SUCCESS)
                    .setAlreadyPaired(true)
                    .build()
                enqueueSend(
                    AapMessage(
                        Channel.ID_BTH,
                        0x8002,
                        resp
                    )
                )
            }
        }
    }

    private fun sendChannelOpenResponse(channelId: Int) {
        val resp = Control.ChannelOpenResponse.newBuilder()
            .setStatus(Common.MessageStatus.STATUS_SUCCESS)
            .build()
        enqueueSend(AapMessage(channelId, Control.ControlMsgType.MESSAGE_CHANNEL_OPEN_RESPONSE_VALUE, resp))
    }

    private fun enqueueSend(message: AapMessage): Boolean {
        if (!running.get()) return false
        return synchronized(sendLock) {
            val h = sendHandler ?: return@synchronized false
            val c = codec ?: return@synchronized false
            if (!running.get()) return@synchronized false
            h.post {
                if (running.get()) {
                    val sent = c.send(message)
                    if (!sent && running.get()) {
                        AppLog.w("AndroidAutoProtocolRunner: send failed; disconnecting dead transport")
                        peerStopReason = "Transport closed"
                        running.set(false)
                        connection.disconnect()
                    }
                }
            }
        }
    }

    private fun buildAdvertisedVideoSpecs(): List<AdvertisedVideoSpec> {
        val result = mutableListOf<AdvertisedVideoSpec>()
        val seen = HashSet<Pair<Control.Service.MediaSinkService.VideoConfiguration.VideoCodecResolutionType, Int>>()

        fun addCandidate(
            w: Int,
            h: Int,
            fps: Int,
            resType: Control.Service.MediaSinkService.VideoConfiguration.VideoCodecResolutionType
        ) {
            if (!seen.add(resType to fps)) return
            val fr = if (fps <= 30) {
                Control.Service.MediaSinkService.VideoConfiguration.VideoFrameRateType._30
            } else {
                Control.Service.MediaSinkService.VideoConfiguration.VideoFrameRateType._60
            }
            val spec = AndroidAutoDisplaySpec(w, h, resType)
            result += AdvertisedVideoSpec(
                width = w,
                height = h,
                fps = fps,
                codecResolution = resType,
                frameRate = fr,
                densityDpi = AndroidAutoDisplayResolver.effectiveDensityDpi(config.densityDpi, spec)
            )
        }

        val primaryFps = if (config.fps <= 30) 30 else 60
        addCandidate(resolvedDisplay.width, resolvedDisplay.height, primaryFps, resolvedDisplay.codecResolution)
        if (primaryFps != 30) {
            addCandidate(resolvedDisplay.width, resolvedDisplay.height, 30, resolvedDisplay.codecResolution)
        }

        if (resolvedDisplay.height > resolvedDisplay.width) {
            addCandidate(
                1080,
                1920,
                30,
                Control.Service.MediaSinkService.VideoConfiguration.VideoCodecResolutionType._1080x1920
            )
            addCandidate(
                720,
                1280,
                30,
                Control.Service.MediaSinkService.VideoConfiguration.VideoCodecResolutionType._720x1280
            )
            addCandidate(
                800,
                480,
                30,
                Control.Service.MediaSinkService.VideoConfiguration.VideoCodecResolutionType._800x480
            )
        } else {
            if (primaryFps == 60) {
                addCandidate(
                    1280,
                    720,
                    60,
                    Control.Service.MediaSinkService.VideoConfiguration.VideoCodecResolutionType._1280x720
                )
            }
            addCandidate(
                1280,
                720,
                30,
                Control.Service.MediaSinkService.VideoConfiguration.VideoCodecResolutionType._1280x720
            )
            addCandidate(
                800,
                480,
                30,
                Control.Service.MediaSinkService.VideoConfiguration.VideoCodecResolutionType._800x480
            )
        }
        return result
    }

    private fun buildServiceDiscoveryResponse(): Control.ServiceDiscoveryResponse {
        val videoCodec = if (config.codec == AndroidAutoVideoCodec.H265) {
            Media.MediaCodecType.MEDIA_CODEC_VIDEO_H265
        } else {
            Media.MediaCodecType.MEDIA_CODEC_VIDEO_H264_BP
        }

        val services = mutableListOf<Control.Service>()

        services += Control.Service.newBuilder()
            .setId(Channel.ID_SEN)
            .setSensorSourceService(
                Control.Service.SensorSourceService.newBuilder()
                    .addSensors(
                        Control.Service.SensorSourceService.Sensor.newBuilder()
                            .setType(Sensors.SensorType.DRIVING_STATUS)
                    )
                    .addSensors(
                        Control.Service.SensorSourceService.Sensor.newBuilder()
                            .setType(Sensors.SensorType.NIGHT)
                    )
                    .build()
            )
            .build()

        val videoSinkBuilder = Control.Service.MediaSinkService.newBuilder()
            .setAvailableType(videoCodec)
            .setAudioType(Media.AudioStreamType.NONE)
            .setAvailableWhileInCall(true)
        advertisedVideoSpecs.forEach { spec ->
            videoSinkBuilder.addVideoConfigs(
                Control.Service.MediaSinkService.VideoConfiguration.newBuilder()
                    .setCodecResolution(spec.codecResolution)
                    .setFrameRate(spec.frameRate)
                    .setDensity(spec.densityDpi)
                    .setPixelAspectRatioE4(10000)
                    .setMarginWidth(0)
                    .setMarginHeight(0)
                    .setVideoCodecType(videoCodec)
                    .build()
            )
        }

        services += Control.Service.newBuilder()
            .setId(Channel.ID_VID)
            .setMediaSinkService(videoSinkBuilder.build())
            .build()

        services += Control.Service.newBuilder()
            .setId(Channel.ID_INP)
            .setInputSourceService(
                Control.Service.InputSourceService.newBuilder()
                    .setTouchscreen(
                        Control.Service.InputSourceService.TouchConfig.newBuilder()
                            .setWidth(resolvedDisplay.width)
                            .setHeight(resolvedDisplay.height)
                            .build()
                    )
                    .addAllKeycodesSupported(
                        listOf(
                            KeyEvent.KEYCODE_HOME,
                            KeyEvent.KEYCODE_BACK,
                            KeyEvent.KEYCODE_CALL,
                            KeyEvent.KEYCODE_ENDCALL,
                            KeyEvent.KEYCODE_DPAD_UP,
                            KeyEvent.KEYCODE_DPAD_DOWN,
                            KeyEvent.KEYCODE_DPAD_LEFT,
                            KeyEvent.KEYCODE_DPAD_RIGHT,
                            KeyEvent.KEYCODE_DPAD_CENTER,
                            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
                            KeyEvent.KEYCODE_MEDIA_NEXT,
                            KeyEvent.KEYCODE_MEDIA_PREVIOUS
                        )
                    )
                    .build()
            )
            .build()

        services += Control.Service.newBuilder()
            .setId(Channel.ID_AU2)
            .setMediaSinkService(
                Control.Service.MediaSinkService.newBuilder()
                    .setAvailableType(Media.MediaCodecType.MEDIA_CODEC_AUDIO_PCM)
                    .setAudioType(Media.AudioStreamType.SYSTEM)
                    .addAudioConfigs(
                        Media.AudioConfiguration.newBuilder()
                            .setSampleRate(16000)
                            .setNumberOfBits(16)
                            .setNumberOfChannels(1)
                            .build()
                    )
                    .build()
            )
            .build()

        if (config.audioSinkEnabled) {
            services += Control.Service.newBuilder()
                .setId(Channel.ID_AU1)
                .setMediaSinkService(
                    Control.Service.MediaSinkService.newBuilder()
                        .setAvailableType(Media.MediaCodecType.MEDIA_CODEC_AUDIO_PCM)
                        .setAudioType(Media.AudioStreamType.SPEECH)
                        .addAudioConfigs(
                            Media.AudioConfiguration.newBuilder()
                                .setSampleRate(16000)
                                .setNumberOfBits(16)
                                .setNumberOfChannels(1)
                                .build()
                        )
                        .build()
                )
                .build()

            services += Control.Service.newBuilder()
                .setId(Channel.ID_AUD)
                .setMediaSinkService(
                    Control.Service.MediaSinkService.newBuilder()
                        .setAvailableType(Media.MediaCodecType.MEDIA_CODEC_AUDIO_PCM)
                        .setAudioType(Media.AudioStreamType.MEDIA)
                        .addAudioConfigs(
                            Media.AudioConfiguration.newBuilder()
                                .setSampleRate(48000)
                                .setNumberOfBits(16)
                                .setNumberOfChannels(2)
                                .build()
                        )
                        .build()
                )
                .build()
        }

        if (config.microphoneEnabled) {
            services += Control.Service.newBuilder()
                .setId(Channel.ID_MIC)
                .setMediaSourceService(
                    Control.Service.MediaSourceService.newBuilder()
                        .setType(Media.MediaCodecType.MEDIA_CODEC_AUDIO_PCM)
                        .setAudioConfig(
                            Media.AudioConfiguration.newBuilder()
                                .setSampleRate(MicCaptureFormat.SAMPLE_RATE_HZ)
                                .setNumberOfBits(MicCaptureFormat.BITS)
                                .setNumberOfChannels(MicCaptureFormat.CHANNELS)
                                .build()
                        )
                        .build()
                )
                .build()
        }

        services += Control.Service.newBuilder()
            .setId(Channel.ID_MPB)
            .setMediaPlaybackService(Control.Service.MediaPlaybackStatusService.newBuilder().build())
            .build()

        return Control.ServiceDiscoveryResponse.newBuilder()
            .setMake(config.vehicleMake)
            .setModel(config.vehicleModel)
            .setYear(config.vehicleYear)
            .setVehicleId("opendrive-01")
            .setHeadUnitMake(config.headUnitMake)
            .setHeadUnitModel(config.headUnitModel)
            .setHeadUnitSoftwareBuild("3")
            .setHeadUnitSoftwareVersion("1.1.1")
            .setDriverPosition(
                if (config.rightHandDrive) Control.DriverPosition.DRIVER_POSITION_RIGHT
                else Control.DriverPosition.DRIVER_POSITION_LEFT
            )
            .setCanPlayNativeMediaDuringVr(false)
            .setDisplayName(config.headUnitModel.ifBlank { config.vehicleMake.ifBlank { "OpenDrive" } })
            .setHeadunitInfo(
                Common.HeadUnitInfo.newBuilder()
                    .setMake(config.vehicleMake)
                    .setModel(config.vehicleModel)
                    .setYear(config.vehicleYear)
                    .setVehicleId("opendrive-01")
                    .setHeadUnitMake(config.headUnitMake)
                    .setHeadUnitModel(config.headUnitModel)
                    .setHeadUnitSoftwareBuild("3")
                    .setHeadUnitSoftwareVersion("1.1.1")
                    .setVehicleType(1)
                    .build()
            )
            .addAllServices(services)
            .build()
    }

    private fun buildHandshakeFailureMessage(failure: HandshakeFailure, detail: String?): String = when {
        failure == HandshakeFailure.PEER_SILENT &&
            config.transport == AndroidAutoTransportMode.HEADUNIT_SERVER_TCP ->
            "No response from Self Mode server at ${config.targetIp}:${config.targetPort} " +
                "(start Head unit server in Android Auto developer settings)"
        !detail.isNullOrBlank() -> "AAP handshake failed ($failure): $detail"
        else -> "AAP handshake failed ($failure)"
    }

    private companion object {
        private val sslCacheLock = Any()
        @Volatile private var cachedSslKey: String? = null
        @Volatile private var cachedSslContext: AapSslContext? = null

        fun sslCacheKey(certUri: String, keyUri: String): String =
            "$certUri|$keyUri"

        fun getOrCreateSslSession(
            context: Context,
            key: String,
            certUri: String,
            keyUri: String
        ): AapSslContext = synchronized(sslCacheLock) {
            val existing = cachedSslContext
            if (existing != null && cachedSslKey == key) {
                return existing.newSession()
            }
            val keyManager = AndroidAutoKeyStore.loadKeyManager(context, certUri, keyUri)
            val created = AapSslContext(keyManager)
            cachedSslKey = key
            cachedSslContext = created
            created.newSession()
        }

        fun invalidateSslSession(key: String) = synchronized(sslCacheLock) {
            if (cachedSslKey == key) {
                cachedSslKey = null
                cachedSslContext = null
            }
        }
    }
}
