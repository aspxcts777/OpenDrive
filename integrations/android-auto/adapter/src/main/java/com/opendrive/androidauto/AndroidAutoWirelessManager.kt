package com.opendrive.androidauto

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.SoftApConfiguration
import android.net.wifi.WifiConfiguration
import android.net.wifi.WifiManager
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import com.andrerinas.openheadunit.aap.ApInterfaceCandidate
import com.andrerinas.openheadunit.aap.BluetoothWakePolicy
import com.andrerinas.openheadunit.aap.HandsFreeWakeEscalationPolicy
import com.andrerinas.openheadunit.aap.LocalHotspotPolicy
import com.andrerinas.openheadunit.aap.NativeCredentialsPolicy
import com.andrerinas.openheadunit.aap.NativeHandoffPolicy
import com.andrerinas.openheadunit.aap.NativeTransport
import com.andrerinas.openheadunit.aap.SoftApBssidPolicy
import com.andrerinas.openheadunit.aap.SoftApNetworkPolicy
import com.andrerinas.openheadunit.aap.WppAction
import com.andrerinas.openheadunit.aap.WppEvent
import com.andrerinas.openheadunit.aap.WppFraming
import com.andrerinas.openheadunit.aap.WppHandshakeSession
import com.andrerinas.openheadunit.aap.WppMessageType
import com.andrerinas.openheadunit.aap.WppStage
import com.andrerinas.openheadunit.aap.protocol.proto.Wireless
import com.andrerinas.openheadunit.connection.P2pInterfaceBssid
import com.andrerinas.openheadunit.connection.P2pSessionOwnership
import com.andrerinas.openheadunit.utils.AppLog
import java.io.Closeable
import java.io.DataInputStream
import java.io.File
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Manages wireless Android Auto Native Mode (Bluetooth RFCOMM AA + HFP AT responder +
 * HFP-AG/HSP-AG wake poke + Wi-Fi P2P quiet host / LocalOnlyHotspot / Manual hotspot +
 * TCP 5288 projection server + mDNS `_aawireless._tcp`).
 *
 * Adapted from DiAuto / open-headunit's wireless handshake and transport policies, tuned for
 * both 5 GHz and 2.4 GHz-only car head units.
 */
class AndroidAutoWirelessManager(
    context: Context,
    private val config: AndroidAutoAdapterConfig,
    private val onStatus: (ssid: String?, ip: String?, status: String) -> Unit,
    private val onClientConnected: (Socket) -> Unit,
    private val onError: (String) -> Unit,
    private val onWifiDirectFallback: (String) -> Unit = {}
) : Closeable {

    data class WifiCreds(
        val ssid: String,
        val passphrase: String,
        val bssid: String,
        val localIp: String,
        val securityMode: Wireless.SecurityMode = Wireless.SecurityMode.WPA2_PERSONAL,
        val accessPointType: Wireless.AccessPointType = Wireless.AccessPointType.DYNAMIC,
        val channelType: Wireless.WifiChannelType = Wireless.WifiChannelType.CHANNELS_24GHZ_ONLY
    )

    private data class WppFrame(val type: Int, val payload: ByteArray)

    private val appContext = context.applicationContext
    private val running = AtomicBoolean(false)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val btListenerLock = Any()
    private val p2pOwnership = P2pSessionOwnership()

    @Volatile private var serverSocket: ServerSocket? = null
    private var tcpAcceptThread: Thread? = null
    @Volatile private var rfcommServerSocket: BluetoothServerSocket? = null
    @Volatile private var hfpServerSocket: BluetoothServerSocket? = null
    private var rfcommAcceptThread: Thread? = null
    private var hfpAcceptThread: Thread? = null
    private var rfcommPokeThread: Thread? = null
    private var hotspotWatchThread: Thread? = null
    private var p2pSetupThread: Thread? = null
    private var p2pWaitThread: Thread? = null
    private var hotspotWaitThread: Thread? = null
    @Volatile private var p2pHandlerThread: HandlerThread? = null
    @Volatile private var p2pHandler: Handler? = null

    private val activeBtSockets = CopyOnWriteArrayList<BluetoothSocket>()
    @Volatile private var activeHandshakeSocket: BluetoothSocket? = null
    @Volatile private var activeHandshakeThread: Thread? = null
    @Volatile private var activePokeSocket: BluetoothSocket? = null

    private val wifiDirectFallbackTriggered = AtomicBoolean(false)
    private val rfcommSessionActive = AtomicBoolean(false)
    private val hasProjectionClient = AtomicBoolean(false)
    private val tcpServerReady = AtomicBoolean(false)
    private val aaListenersClosedForSession = AtomicBoolean(false)

    @Volatile private var handoffSettlingUntilMs: Long = 0L
    @Volatile private var handoffSettledListener: (() -> Unit)? = null
    private val btAcceptGeneration = AtomicInteger(0)
    private var btStateReceiverRegistered = false
    private val handsFreeStandDownSince = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val escalatedWakeAttempts = AtomicInteger(0)
    @Volatile private var lastEscalatedWakeAtMs: Long = 0L
    @Volatile private var pokesSinceLastAccept: Int = 0
    @Volatile private var handsFreeSkipLogged: Boolean = false

    @Volatile private var nsdManager: NsdManager? = null
    @Volatile private var nsdListener: NsdManager.RegistrationListener? = null
    @Volatile private var localOnlyHotspot: WifiManager.LocalOnlyHotspotReservation? = null
    @Volatile private var multicastLock: WifiManager.MulticastLock? = null
    @Volatile private var wifiPerfLock: WifiManager.WifiLock? = null
    @Volatile private var wifiLowLatencyLock: WifiManager.WifiLock? = null
    @Volatile private var p2pManager: WifiP2pManager? = null
    @Volatile private var p2pChannel: WifiP2pManager.Channel? = null

    @Volatile private var currentCreds: WifiCreds? = null

    private val btStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
            val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
            if (!running.get()) return
            if (state == BluetoothAdapter.STATE_ON) {
                AppLog.i("AndroidAutoWirelessManager: Bluetooth turned ON, ensuring RFCOMM listeners and wake loop")
                if (!hasProjectionClient.get() && !aaListenersClosedForSession.get()) {
                    startBluetoothRfcommServer()
                    startHfpRfcommServer()
                    startBluetoothAutoPoke()
                }
            }
        }
    }

    fun start() {
        if (!running.compareAndSet(false, true)) return
        p2pOwnership.start()
        val preStartIfaces = snapshotInterfaceNames()
        acquireMulticastLock()
        acquireWifiPerformanceLocks()
        startTcpServer()
        registerNsd()
        registerBtStateReceiver()
        when (config.hotspotMode) {
            AndroidAutoHotspotMode.WIFI_P2P -> startWifiP2pGroup(preStartIfaces)
            AndroidAutoHotspotMode.LOCAL_ONLY_HOTSPOT -> startLocalOnlyHotspot(preStartIfaces)
            AndroidAutoHotspotMode.MANUAL -> startManualHotspot()
        }
        startHfpRfcommServer()
        startBluetoothRfcommServer()
        startBluetoothAutoPoke()
    }

    override fun close() {
        if (!running.compareAndSet(true, false)) return
        p2pOwnership.stop()
        btAcceptGeneration.incrementAndGet()
        mainHandler.removeCallbacksAndMessages(null)
        p2pHandler?.removeCallbacksAndMessages(null)
        unregisterBtStateReceiver()
        closeAaListenersForSession()
        runCatching { hfpServerSocket?.close() }
        hfpServerSocket = null
        runCatching { activePokeSocket?.close() }
        activePokeSocket = null
        runCatching { activeHandshakeSocket?.close() }
        activeHandshakeSocket = null
        activeBtSockets.forEach { sock -> runCatching { sock.close() } }
        activeBtSockets.clear()
        rfcommPokeThread?.interrupt()
        activeHandshakeThread?.interrupt()
        rfcommAcceptThread?.interrupt()
        hfpAcceptThread?.interrupt()
        hotspotWatchThread?.interrupt()
        p2pSetupThread?.interrupt()
        p2pWaitThread?.interrupt()
        hotspotWaitThread?.interrupt()
        tcpAcceptThread?.interrupt()
        runCatching { serverSocket?.close() }
        serverSocket = null
        tcpServerReady.set(false)
        unregisterNsd()
        runCatching { wifiLowLatencyLock?.let { if (it.isHeld) it.release() } }
        wifiLowLatencyLock = null
        runCatching { wifiPerfLock?.let { if (it.isHeld) it.release() } }
        wifiPerfLock = null
        runCatching { multicastLock?.let { if (it.isHeld) it.release() } }
        multicastLock = null
        runCatching { localOnlyHotspot?.close() }
        localOnlyHotspot = null
        removeP2pGroupBlockingAndCloseChannel()
    }

    fun awaitClosed(timeoutMillis: Long) {
        val deadline = System.currentTimeMillis() + timeoutMillis.coerceAtLeast(0L)
        listOf(
            rfcommPokeThread,
            activeHandshakeThread,
            rfcommAcceptThread,
            hfpAcceptThread,
            tcpAcceptThread,
            hotspotWatchThread,
            p2pSetupThread,
            p2pWaitThread,
            hotspotWaitThread,
            p2pHandlerThread
        ).forEach { thread ->
            val remaining = (deadline - System.currentTimeMillis()).coerceAtLeast(1L)
            if (thread != null && thread.isAlive && Thread.currentThread() !== thread) {
                runCatching { thread.join(remaining) }
            }
        }
    }

    private fun closeAaListenersForSession() {
        aaListenersClosedForSession.set(true)
        synchronized(btListenerLock) {
            runCatching { rfcommServerSocket?.close() }
            rfcommServerSocket = null
        }
    }

    /** Re-arms incoming Bluetooth/TCP projection listeners after a clean peer disconnect. */
    fun reopenForNextSession() {
        if (!running.get()) return
        hasProjectionClient.set(false)
        handoffSettlingUntilMs = 0L
        aaListenersClosedForSession.set(false)
        startBluetoothRfcommServer()
        startBluetoothAutoPoke()
    }

    private fun registerBtStateReceiver() {
        if (btStateReceiverRegistered) return
        runCatching {
            val filter = IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                appContext.registerReceiver(btStateReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                appContext.registerReceiver(btStateReceiver, filter)
            }
            btStateReceiverRegistered = true
        }
    }

    private fun unregisterBtStateReceiver() {
        if (!btStateReceiverRegistered) return
        btStateReceiverRegistered = false
        runCatching { appContext.unregisterReceiver(btStateReceiver) }
    }

    @SuppressLint("MissingPermission")
    private fun removeP2pGroupBlockingAndCloseChannel() {
        val mgr = p2pManager
        val ch = p2pChannel
        p2pManager = null
        p2pChannel = null
        if (mgr != null && ch != null) {
            val isMain = Looper.myLooper() == Looper.getMainLooper()
            if (!isMain && p2pHandlerThread != null && Thread.currentThread() !== p2pHandlerThread) {
                val latch = CountDownLatch(1)
                runCatching {
                    mgr.removeGroup(ch, object : WifiP2pManager.ActionListener {
                        override fun onSuccess() { latch.countDown() }
                        override fun onFailure(reason: Int) { latch.countDown() }
                    })
                }.onFailure { latch.countDown() }
                runCatching { latch.await(1_200L, TimeUnit.MILLISECONDS) }
            } else {
                runCatching { mgr.removeGroup(ch, null) }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                runCatching { ch.close() }
            }
        }
        p2pHandler?.removeCallbacksAndMessages(null)
        p2pHandler = null
        runCatching { p2pHandlerThread?.quitSafely() }
        p2pHandlerThread = null
    }

    private fun acquireMulticastLock() {
        if (multicastLock?.isHeld == true) return
        val wifiMgr = appContext.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
        runCatching {
            val lock = wifiMgr.createMulticastLock("opendrive-aa-mdns").apply {
                setReferenceCounted(false)
                acquire()
            }
            multicastLock = lock
        }
    }

    @Suppress("DEPRECATION")
    private fun acquireWifiPerformanceLocks() {
        val wifiMgr = appContext.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
        runCatching {
            if (wifiPerfLock == null) {
                wifiPerfLock = wifiMgr.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "opendrive-aa-perf").apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && wifiLowLatencyLock == null) {
                wifiLowLatencyLock = wifiMgr.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "opendrive-aa-ll").apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }
        }
    }

    private fun startTcpServer() {
        tcpAcceptThread = Thread({
            try {
                val ss = ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(AA_TCP_PORT))
                }
                serverSocket = ss
                tcpServerReady.set(true)
                AppLog.i("AndroidAutoWirelessManager: listening on TCP port $AA_TCP_PORT")
                while (running.get() && !ss.isClosed) {
                    val client = ss.accept()
                    hasProjectionClient.set(true)
                    handoffSettlingUntilMs = 0L
                    closeAaListenersForSession()
                    runCatching { handoffSettledListener?.invoke() }
                    runCatching { activePokeSocket?.close() }
                    activePokeSocket = null
                    rfcommPokeThread?.interrupt()
                    AppLog.i("AndroidAutoWirelessManager: accepted projection socket from ${client.inetAddress?.hostAddress}")
                    onClientConnected(client)
                }
            } catch (e: Exception) {
                tcpServerReady.set(false)
                if (running.get()) {
                    AppLog.e("AndroidAutoWirelessManager: TCP server failed", e)
                    onError(e.message ?: "TCP server error")
                }
            }
        }, "OpenDrive-AA-TcpServer").apply {
            isDaemon = true
            start()
        }
    }

    private fun registerNsd() {
        val mgr = appContext.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return
        nsdManager = mgr
        val info = NsdServiceInfo().apply {
            serviceName = "OpenDrive-AA"
            serviceType = "_aawireless._tcp."
            port = AA_TCP_PORT
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(serviceInfo: NsdServiceInfo) {
                AppLog.i("AndroidAutoWirelessManager: NSD registered ${serviceInfo.serviceName}")
            }
            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                AppLog.w("AndroidAutoWirelessManager: NSD registration failed ($errorCode)")
            }
            override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) {}
            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {}
        }
        nsdListener = listener
        runCatching { mgr.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener) }
    }

    private fun unregisterNsd() {
        val mgr = nsdManager ?: return
        val listener = nsdListener ?: return
        nsdListener = null
        runCatching { mgr.unregisterService(listener) }
    }

    fun switchToHotspotFallback() {
        if (!running.get()) return
        triggerWifiDirectFallback(snapshotInterfaceNames())
    }

    @SuppressLint("MissingPermission")
    private fun startWifiP2pGroup(preStartIfaces: Set<String>) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            AppLog.i("AndroidAutoWirelessManager: Wi-Fi P2P custom passphrase requires API 29+, triggering hotspot fallback")
            triggerWifiDirectFallback(preStartIfaces)
            return
        }
        val mgr = appContext.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
        if (mgr == null) {
            triggerWifiDirectFallback(preStartIfaces)
            return
        }
        val wifiMgr = appContext.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val supports5Ghz = wifiMgr?.is5GHzBandSupported == true
        val candidateBands = preferredP2pOperatingBands(supports5Ghz)
        val ownershipGen = p2pOwnership.generation
        p2pOwnership.expect(DEFAULT_P2P_SSID)

        val p2pThread = HandlerThread("OpenDrive-AA-P2p").apply { start() }
        val workerHandler = Handler(p2pThread.looper)
        p2pHandlerThread = p2pThread
        p2pHandler = workerHandler
        p2pManager = mgr
        val channel = mgr.initialize(appContext, p2pThread.looper) {
            AppLog.w("AndroidAutoWirelessManager: Wi-Fi P2P channel disconnected")
        }
        p2pChannel = channel
        val initialBandLabel = p2pBandLabel(candidateBands.first())
        onStatus(null, null, "Connecting via Wi-Fi Direct ($initialBandLabel)...")

        p2pSetupThread = Thread({
            if (!running.get() || wifiDirectFallbackTriggered.get() || !p2pOwnership.current(ownershipGen)) return@Thread
            clearExistingP2pGroup(mgr, channel)
            val attemptCreate = object {
                fun launch(bandIndex: Int, retries: Int) {
                    if (!running.get() || wifiDirectFallbackTriggered.get() || !p2pOwnership.current(ownershipGen)) return
                    val band = candidateBands[bandIndex]
                    val hasNextBand = bandIndex + 1 < candidateBands.size
                    val callback = object : WifiP2pManager.ActionListener {
                        override fun onSuccess() {
                            if (!running.get() || wifiDirectFallbackTriggered.get() || !p2pOwnership.created(ownershipGen)) return
                            awaitP2pGroupReady(
                                mgr = mgr,
                                channel = channel,
                                preStartIfaces = preStartIfaces,
                                requestedBand = band,
                                onRetryNextBand = if (hasNextBand) {
                                    {
                                        AppLog.w("AndroidAutoWirelessManager: Wi-Fi Direct ${p2pBandLabel(band)} did not yield an IP, retrying on ${p2pBandLabel(candidateBands[bandIndex + 1])}")
                                        removeGroupSync(mgr, channel)
                                        workerHandler.postDelayed({ launch(bandIndex + 1, 0) }, 250L)
                                    }
                                } else {
                                    null
                                }
                            )
                        }

                        override fun onFailure(reason: Int) {
                            if (!running.get() || wifiDirectFallbackTriggered.get() || !p2pOwnership.current(ownershipGen)) return
                            val retryable = reason == WifiP2pManager.BUSY || reason == WifiP2pManager.ERROR
                            val maxRetries = if (hasNextBand) {
                                if (reason == WifiP2pManager.BUSY) 1 else 0
                            } else {
                                2
                            }
                            if (retryable && retries < maxRetries) {
                                val nextRetry = retries + 1
                                AppLog.w("AndroidAutoWirelessManager: Wi-Fi P2P ${p2pBandLabel(band)} createGroup failed ($reason), retrying ($nextRetry/$maxRetries)")
                                removeGroupSync(mgr, channel)
                                workerHandler.postDelayed({ launch(bandIndex, nextRetry) }, 400L * nextRetry)
                            } else if (hasNextBand) {
                                val nextBand = candidateBands[bandIndex + 1]
                                AppLog.w("AndroidAutoWirelessManager: Wi-Fi P2P ${p2pBandLabel(band)} createGroup failed ($reason), switching to ${p2pBandLabel(nextBand)}")
                                removeGroupSync(mgr, channel)
                                onStatus(null, null, "Connecting via Wi-Fi Direct (${p2pBandLabel(nextBand)})...")
                                workerHandler.postDelayed({ launch(bandIndex + 1, 0) }, 250L)
                            } else {
                                AppLog.w("AndroidAutoWirelessManager: Wi-Fi P2P createGroup failed ($reason), falling back to local hotspot")
                                triggerWifiDirectFallback(preStartIfaces)
                            }
                        }
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        val cfg = WifiP2pConfig.Builder()
                            .setNetworkName(DEFAULT_P2P_SSID)
                            .setPassphrase(DEFAULT_P2P_PASSPHRASE)
                            .setGroupOperatingBand(band)
                            .enablePersistentMode(false)
                            .build()
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                            cfg.groupOwnerIntent = WifiP2pConfig.GROUP_OWNER_INTENT_MAX
                        }
                        runCatching { mgr.createGroup(channel, cfg, callback) }.onFailure {
                            if (hasNextBand) {
                                val nextBand = candidateBands[bandIndex + 1]
                                AppLog.w("AndroidAutoWirelessManager: createGroup ${p2pBandLabel(band)} threw ${it.message}, switching to ${p2pBandLabel(nextBand)}")
                                removeGroupSync(mgr, channel)
                                onStatus(null, null, "Connecting via Wi-Fi Direct (${p2pBandLabel(nextBand)})...")
                                workerHandler.postDelayed({ launch(bandIndex + 1, 0) }, 250L)
                            } else {
                                AppLog.w("AndroidAutoWirelessManager: createGroup threw ${it.message}, falling back to local hotspot")
                                triggerWifiDirectFallback(preStartIfaces)
                            }
                        }
                    } else {
                        triggerWifiDirectFallback(preStartIfaces)
                    }
                }
            }
            workerHandler.post { attemptCreate.launch(bandIndex = 0, retries = 0) }
        }, "OpenDrive-AA-P2pSetup").apply {
            isDaemon = true
            start()
        }
    }

    @SuppressLint("MissingPermission")
    private fun removeGroupSync(mgr: WifiP2pManager, channel: WifiP2pManager.Channel) {
        val latch = CountDownLatch(1)
        runCatching {
            mgr.removeGroup(channel, object : WifiP2pManager.ActionListener {
                override fun onSuccess() { latch.countDown() }
                override fun onFailure(reason: Int) { latch.countDown() }
            })
        }.onFailure { latch.countDown() }
        runCatching { latch.await(1_000L, TimeUnit.MILLISECONDS) }
    }

    @SuppressLint("MissingPermission")
    private fun clearExistingP2pGroup(mgr: WifiP2pManager, channel: WifiP2pManager.Channel) {
        val latch = CountDownLatch(1)
        var hasExisting = false
        runCatching {
            mgr.requestGroupInfo(channel) { grp ->
                hasExisting = grp != null
                latch.countDown()
            }
        }.onFailure { latch.countDown() }
        runCatching { latch.await(400L, TimeUnit.MILLISECONDS) }
        if (hasExisting && running.get()) {
            removeGroupSync(mgr, channel)
        }
    }

    @SuppressLint("MissingPermission")
    private fun awaitP2pGroupReady(
        mgr: WifiP2pManager,
        channel: WifiP2pManager.Channel,
        preStartIfaces: Set<String>,
        requestedBand: Int,
        onRetryNextBand: (() -> Unit)? = null
    ) {
        p2pWaitThread = Thread({
            val timeoutMs = if (onRetryNextBand != null) 5_000L else 10_000L
            val deadline = System.currentTimeMillis() + timeoutMs
            while (running.get() && !wifiDirectFallbackTriggered.get() && System.currentTimeMillis() < deadline) {
                val latch = CountDownLatch(1)
                var group: WifiP2pGroup? = null
                runCatching {
                    mgr.requestGroupInfo(channel) { g ->
                        group = g
                        latch.countDown()
                    }
                }.onFailure { latch.countDown() }
                runCatching { latch.await(450L, TimeUnit.MILLISECONDS) }

                val g = group
                if (g != null && !g.networkName.isNullOrBlank()) {
                    val ssid = g.networkName
                    val psk = g.passphrase?.takeIf { it.isNotBlank() } ?: DEFAULT_P2P_PASSPHRASE
                    val ifaceName = runCatching { g.`interface` }.getOrNull()
                    val ip = (ifaceName?.let(::findIpv4ForInterface))
                        ?: findLocalHotspotIp(preStartIfaces, preferP2p = true)
                        ?: requestP2pConnectionIp(mgr, channel)
                    if (ip != null) {
                        val bssid = SoftApBssidPolicy.choose(
                            staticOverride = g.owner?.deviceAddress,
                            shellMac = ifaceName?.let(::readSysfsMac),
                            hardwareAddress = ifaceName?.let(::findMacForInterface),
                            ipv6DerivedMac = P2pInterfaceBssid.read(ifaceName)
                        )
                        val freqMhz = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) g.frequency else 0
                        val is5GhzFreq = freqMhz in 5150..5895
                        val is5Ghz = is5GhzFreq ||
                            (freqMhz <= 0 && requestedBand == WifiP2pConfig.GROUP_OWNER_BAND_5GHZ)
                        val activeBandLabel = when {
                            is5GhzFreq -> "5 GHz"
                            freqMhz in 2400..2500 -> "2.4 GHz"
                            else -> p2pBandLabel(requestedBand)
                        }
                        val channelType = if (is5Ghz) {
                            Wireless.WifiChannelType.CHANNELS_DUAL_BAND
                        } else {
                            Wireless.WifiChannelType.CHANNELS_24GHZ_ONLY
                        }
                        val creds = WifiCreds(
                            ssid = ssid,
                            passphrase = psk,
                            bssid = bssid,
                            localIp = ip,
                            securityMode = p2pSecurityMode(g),
                            accessPointType = Wireless.AccessPointType.DYNAMIC,
                            channelType = channelType
                        )
                        currentCreds = creds
                        onStatus(
                            creds.ssid,
                            creds.localIp,
                            "Connecting via Wi-Fi Direct ($activeBandLabel)"
                        )
                        return@Thread
                    }
                }
                runCatching { Thread.sleep(200L) }
            }
            if (running.get() && !wifiDirectFallbackTriggered.get()) {
                if (onRetryNextBand != null) {
                    onRetryNextBand()
                } else {
                    AppLog.w("AndroidAutoWirelessManager: Wi-Fi Direct group did not yield an IP, triggering local hotspot fallback")
                    triggerWifiDirectFallback(preStartIfaces)
                }
            }
        }, "OpenDrive-AA-P2pWait").apply {
            isDaemon = true
            start()
        }
    }

    @SuppressLint("MissingPermission")
    private fun requestP2pConnectionIp(
        mgr: WifiP2pManager,
        channel: WifiP2pManager.Channel
    ): String? {
        val latch = CountDownLatch(1)
        var resolvedIp: String? = null
        runCatching {
            mgr.requestConnectionInfo(channel) { info ->
                val addr = info?.takeIf { it.groupFormed }?.groupOwnerAddress
                if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isAnyLocalAddress) {
                    resolvedIp = addr.hostAddress
                }
                latch.countDown()
            }
        }.onFailure { latch.countDown() }
        runCatching { latch.await(400L, TimeUnit.MILLISECONDS) }
        return resolvedIp
    }

    @Suppress("DEPRECATION")
    private fun disconnectTwoPointFourStationIfNeeded(wifiMgr: WifiManager) {
        if (!wifiMgr.is5GHzBandSupported || Build.VERSION.SDK_INT !in 30..32) return
        val conn = runCatching { wifiMgr.connectionInfo }.getOrNull() ?: return
        val associated24 = conn.supplicantState == android.net.wifi.SupplicantState.COMPLETED &&
            conn.frequency in 2412..2484
        if (!associated24) return
        AppLog.i("AndroidAutoWirelessManager: Disconnecting 2.4 GHz station (${conn.frequency} MHz) so LocalOnlyHotspot can run on 5 GHz")
        runCatching { wifiMgr.disconnect() }
    }

    @Suppress("DEPRECATION")
    private fun requestLocalOnlyHotspot(
        wifiMgr: WifiManager,
        callback: WifiManager.LocalOnlyHotspotCallback
    ) {
        val supports5Ghz = wifiMgr.is5GHzBandSupported
        if (supports5Ghz && (Build.VERSION.SDK_INT == Build.VERSION_CODES.TIRAMISU || Build.VERSION.SDK_INT >= 36)) {
            val started = runCatching {
                val builder = SoftApConfiguration.Builder()
                SoftApConfiguration.Builder::class.java.getMethod("setSsid", String::class.java)
                    .invoke(builder, "OpenDrive-${UUID.randomUUID().toString().take(6)}")
                SoftApConfiguration.Builder::class.java.getMethod(
                    "setPassphrase",
                    String::class.java,
                    Int::class.javaPrimitiveType
                ).invoke(
                    builder,
                    UUID.randomUUID().toString().replace("-", "").take(20),
                    SoftApConfiguration.SECURITY_TYPE_WPA2_PSK
                )
                val stationFreq = runCatching { wifiMgr.connectionInfo?.frequency }.getOrNull()
                val channel = LocalHotspotPolicy.preferredFiveGhzChannel(stationFreq)
                runCatching {
                    SoftApConfiguration.Builder::class.java.getMethod(
                        "setChannel",
                        Int::class.javaPrimitiveType,
                        Int::class.javaPrimitiveType
                    ).invoke(builder, channel, SoftApConfiguration.BAND_5GHZ)
                }.onFailure {
                    SoftApConfiguration.Builder::class.java.getMethod("setBand", Int::class.javaPrimitiveType)
                        .invoke(builder, SoftApConfiguration.BAND_5GHZ)
                }
                val method = if (Build.VERSION.SDK_INT >= 36) {
                    "startLocalOnlyHotspotWithConfiguration"
                } else {
                    "startLocalOnlyHotspot"
                }
                WifiManager::class.java.getMethod(
                    method,
                    SoftApConfiguration::class.java,
                    Executor::class.java,
                    WifiManager.LocalOnlyHotspotCallback::class.java
                ).invoke(wifiMgr, builder.build(), Executor { mainHandler.post(it) }, callback)
                true
            }.getOrDefault(false)
            if (started) return
        }
        wifiMgr.startLocalOnlyHotspot(callback, mainHandler)
    }

    @SuppressLint("MissingPermission")
    private fun startLocalOnlyHotspot(preStartIfaces: Set<String>, attempt: Int = 0) {
        if (!running.get()) return
        val wifiMgr = appContext.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        if (wifiMgr == null) {
            onError("Wi-Fi service unavailable")
            return
        }
        if (attempt == 0) {
            disconnectTwoPointFourStationIfNeeded(wifiMgr)
        }
        val previousAddresses = activeInterfaces().mapNotNull { iface ->
            firstSiteLocalIpv4(iface)
        }.toSet()
        val upstreams = upstreamInterfaceNames()
        onStatus(null, null, "Starting LocalOnlyHotspot...")
        requestLocalOnlyHotspot(wifiMgr, object : WifiManager.LocalOnlyHotspotCallback() {
            override fun onStarted(reservation: WifiManager.LocalOnlyHotspotReservation) {
                if (!running.get()) {
                    runCatching { reservation.close() }
                    return
                }
                localOnlyHotspot = reservation
                acquireMulticastLock()
                val (ssid, psk, configuredBssid, secMode) = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    val cfg = reservation.softApConfiguration
                    val resolvedPsk = cfg?.passphrase.orEmpty()
                    TripleAndSec(
                        ssid = unquote(cfg?.ssid) ?: "OpenDriveAA",
                        psk = resolvedPsk,
                        bssid = cfg?.bssid?.toString().orEmpty(),
                        sec = if (resolvedPsk.isBlank()) Wireless.SecurityMode.OPEN else mapSoftApSecurity(cfg?.securityType)
                    )
                } else {
                    @Suppress("DEPRECATION")
                    val cfg = reservation.wifiConfiguration
                    val rawPsk = unquote(cfg?.preSharedKey).orEmpty()
                    TripleAndSec(
                        ssid = unquote(cfg?.SSID) ?: "OpenDriveAA",
                        psk = rawPsk,
                        bssid = cfg?.BSSID.orEmpty(),
                        sec = if (rawPsk.isBlank()) Wireless.SecurityMode.OPEN else Wireless.SecurityMode.WPA2_PERSONAL
                    )
                }
                hotspotWaitThread = Thread({
                    val picked = awaitLocalHotspotCandidate(previousAddresses, upstreams, timeoutMs = 4_500L)
                    val ip = picked?.siteLocalIpv4
                        ?: awaitHotspotIp(preStartIfaces, preferP2p = false, timeoutMs = 1_500L)
                        ?: "192.168.43.1"
                    if (!running.get()) return@Thread
                    val ifaceName = picked?.name
                    val resolvedBssid = SoftApBssidPolicy.choose(
                        staticOverride = configuredBssid,
                        shellMac = ifaceName?.let(::readSysfsMac),
                        hardwareAddress = ifaceName?.let(::findMacForInterface),
                        ipv6DerivedMac = P2pInterfaceBssid.read(ifaceName)
                    ).ifBlank { findApMac(preStartIfaces) }
                    val channelType = if (wifiMgr.is5GHzBandSupported) {
                        Wireless.WifiChannelType.CHANNELS_DUAL_BAND
                    } else {
                        Wireless.WifiChannelType.CHANNELS_24GHZ_ONLY
                    }
                    val creds = WifiCreds(
                        ssid = ssid,
                        passphrase = psk,
                        bssid = resolvedBssid,
                        localIp = ip,
                        securityMode = secMode,
                        accessPointType = Wireless.AccessPointType.DYNAMIC,
                        channelType = channelType
                    )
                    currentCreds = creds
                    onStatus(ssid, ip, "Connecting via Local Hotspot")
                }, "OpenDrive-AA-LohWait").apply {
                    isDaemon = true
                    start()
                }
            }

            override fun onFailed(reason: Int) {
                if (!running.get()) return
                val retryable = reason == WifiManager.LocalOnlyHotspotCallback.ERROR_INCOMPATIBLE_MODE ||
                    reason == WifiManager.LocalOnlyHotspotCallback.ERROR_GENERIC ||
                    reason == WifiManager.LocalOnlyHotspotCallback.ERROR_NO_CHANNEL
                if (retryable && attempt < 4) {
                    val nextAttempt = attempt + 1
                    AppLog.w("AndroidAutoWirelessManager: LocalOnlyHotspot failed ($reason), retrying ($nextAttempt/4)")
                    mainHandler.postDelayed({
                        startLocalOnlyHotspot(preStartIfaces, nextAttempt)
                    }, 500L * nextAttempt)
                    return
                }
                val fallbackIp = findLocalHotspotIp(preStartIfaces, preferP2p = false)
                if (fallbackIp != null) {
                    currentCreds = WifiCreds(
                        ssid = "OpenDrive-LAN",
                        passphrase = "",
                        bssid = findApMac(preStartIfaces),
                        localIp = fallbackIp,
                        securityMode = Wireless.SecurityMode.OPEN
                    )
                    onStatus("LAN", fallbackIp, "Listening on $fallbackIp:$AA_TCP_PORT")
                } else if (config.manualHotspotSsid.isNotBlank()) {
                    AppLog.w("AndroidAutoWirelessManager: LocalOnlyHotspot failed ($reason), falling back to manual hotspot")
                    startManualHotspot()
                } else if (config.hotspotMode == AndroidAutoHotspotMode.LOCAL_ONLY_HOTSPOT &&
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                ) {
                    AppLog.w("AndroidAutoWirelessManager: LocalOnlyHotspot failed ($reason), falling back to Wi-Fi P2P")
                    startWifiP2pGroupFallback(preStartIfaces)
                } else {
                    onError("Failed to start hotspot (reason=$reason)")
                }
            }
        })
    }

    private fun startWifiP2pGroupFallback(preStartIfaces: Set<String>) {
        if (p2pManager != null) {
            onError("Could not start Wi-Fi P2P or Local Hotspot. Ensure Wi-Fi and Location are enabled.")
            return
        }
        startWifiP2pGroup(preStartIfaces)
    }

    private fun triggerWifiDirectFallback(preStartIfaces: Set<String>) {
        if (!running.get()) return
        if (!wifiDirectFallbackTriggered.compareAndSet(false, true)) return

        onWifiDirectFallback(WIFI_DIRECT_FALLBACK_MESSAGE)
        onStatus(null, null, WIFI_DIRECT_FALLBACK_MESSAGE)

        hotspotWatchThread = Thread({
            removeP2pGroupBlockingAndCloseChannel()
            val wifiMgr = appContext.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            val chType = if (wifiMgr?.is5GHzBandSupported == true) {
                Wireless.WifiChannelType.CHANNELS_DUAL_BAND
            } else {
                Wireless.WifiChannelType.CHANNELS_24GHZ_ONLY
            }
            val lanGraceDeadline = System.currentTimeMillis() + 3_000L
            while (running.get()) {
                val apCandidate = findActiveSystemHotspotCandidate(preStartIfaces)
                val ip = apCandidate?.siteLocalIpv4 ?: if (System.currentTimeMillis() >= lanGraceDeadline) {
                    findAnyPrivateLanIp()
                } else {
                    null
                }
                if (ip != null) {
                    val (reflectedSsid, reflectedPsk) = readReflectedSystemHotspotCreds()
                    val ssid = config.manualHotspotSsid.trim()
                        .ifBlank { reflectedSsid?.takeIf { it.isNotBlank() } ?: "Headunit-Hotspot" }
                    val psk = config.manualHotspotPassphrase.ifBlank { reflectedPsk.orEmpty() }
                    val ifaceName = apCandidate?.name
                    val bssid = SoftApBssidPolicy.choose(
                        staticOverride = null,
                        shellMac = ifaceName?.let(::readSysfsMac),
                        hardwareAddress = ifaceName?.let(::findMacForInterface),
                        ipv6DerivedMac = P2pInterfaceBssid.read(ifaceName)
                    ).ifBlank { findApMac(preStartIfaces) }
                    val creds = WifiCreds(
                        ssid = ssid,
                        passphrase = psk,
                        bssid = bssid,
                        localIp = ip,
                        securityMode = if (psk.isBlank()) Wireless.SecurityMode.OPEN else Wireless.SecurityMode.WPA2_PERSONAL,
                        accessPointType = Wireless.AccessPointType.STATIC,
                        channelType = chType
                    )
                    currentCreds = creds
                    onStatus(ssid, ip, "Local Hotspot ready · $ip")
                    if (!rfcommSessionActive.get() && !hasProjectionClient.get() && rfcommPokeThread?.isAlive != true) {
                        startBluetoothAutoPoke()
                    }
                    return@Thread
                }
                runCatching { Thread.sleep(400L) }
            }
        }, "OpenDrive-AA-HotspotWatch").apply {
            isDaemon = true
            start()
        }
    }

    private fun awaitLocalHotspotCandidate(
        previousAddresses: Set<String>,
        upstreams: Set<String>,
        timeoutMs: Long
    ): ApInterfaceCandidate? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (running.get() && System.currentTimeMillis() < deadline) {
            val candidates = activeInterfaces().map { iface ->
                ApInterfaceCandidate(
                    name = iface.name,
                    isLoopback = iface.isLoopback,
                    isUp = iface.isUp,
                    siteLocalIpv4 = firstSiteLocalIpv4(iface)
                )
            }
            LocalHotspotPolicy.pick(candidates, previousAddresses, upstreams)?.let { return it }
            runCatching { Thread.sleep(150L) }
        }
        return null
    }

    @Suppress("DEPRECATION")
    private fun findActiveSystemHotspotCandidate(preStartIfaces: Set<String>): ApInterfaceCandidate? {
        val wifiMgr = appContext.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val stationIp = runCatching {
            val ipInt = wifiMgr?.connectionInfo?.ipAddress ?: 0
            if (ipInt != 0) {
                "${ipInt and 0xff}.${(ipInt shr 8) and 0xff}.${(ipInt shr 16) and 0xff}.${(ipInt shr 24) and 0xff}"
            } else null
        }.getOrNull()
        val candidates = activeInterfaces().map { iface ->
            ApInterfaceCandidate(
                name = iface.name,
                isLoopback = iface.isLoopback,
                isUp = iface.isUp,
                siteLocalIpv4 = firstSiteLocalIpv4(iface)
            )
        }
        val apEnabled = isSystemWifiApEnabled()
        if (apEnabled) {
            SoftApNetworkPolicy.pickApInterface(candidates, stationIpv4 = stationIp)?.let { return it }
        }

        return candidates.firstOrNull { candidate ->
            val n = candidate.name.lowercase()
            candidate.isUp && !candidate.isLoopback && candidate.siteLocalIpv4 != null &&
                SoftApNetworkPolicy.isApHost(candidate, stationIp) &&
                (
                    n.contains("ap") || n.contains("swlan") || n.contains("softap") ||
                        candidate.siteLocalIpv4!!.startsWith("192.168.43.") ||
                        (preStartIfaces.isNotEmpty() && candidate.name !in preStartIfaces)
                    )
        }
    }

    private fun findAnyPrivateLanIp(): String? {
        val upstreams = upstreamInterfaceNames()
        val candidates = activeInterfaces().map { iface ->
            ApInterfaceCandidate(
                name = iface.name,
                isLoopback = iface.isLoopback,
                isUp = iface.isUp,
                siteLocalIpv4 = firstSiteLocalIpv4(iface)
            )
        }
        return candidates.firstOrNull { c ->
            c.isUp && !c.isLoopback && c.siteLocalIpv4 != null &&
                c.name !in upstreams &&
                !c.name.startsWith("tun") &&
                !c.name.startsWith("rmnet") &&
                !c.name.startsWith("ccmni") &&
                !c.name.startsWith("seth_lte") &&
                !c.name.startsWith("dummy")
        }?.siteLocalIpv4
    }

    private fun isSystemWifiApEnabled(): Boolean {
        val wifiMgr = appContext.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return false
        val enabledFlag = runCatching {
            wifiMgr.javaClass.getMethod("isWifiApEnabled").invoke(wifiMgr) as? Boolean == true
        }.getOrDefault(false)
        if (enabledFlag) return true
        val apState = runCatching {
            (wifiMgr.javaClass.getMethod("getWifiApState").invoke(wifiMgr) as? Number)?.toInt()
        }.getOrNull()
        return apState == 13
    }

    @Suppress("DEPRECATION")
    private fun readReflectedSystemHotspotCreds(): Pair<String?, String?> {
        val wifiMgr = appContext.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            ?: return null to null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val softAp = runCatching {
                wifiMgr.javaClass.getMethod("getSoftApConfiguration").invoke(wifiMgr) as? SoftApConfiguration
            }.getOrNull()
            if (softAp != null) {
                return unquote(softAp.ssid) to softAp.passphrase
            }
        }
        val legacyCfg = runCatching {
            wifiMgr.javaClass.getMethod("getWifiApConfiguration").invoke(wifiMgr) as? WifiConfiguration
        }.getOrNull()
        return unquote(legacyCfg?.SSID) to unquote(legacyCfg?.preSharedKey)
    }

    private fun startManualHotspot() {
        val ssid = config.manualHotspotSsid.trim()
        if (ssid.isBlank()) {
            onError("Manual hotspot SSID is not configured in Android Auto Settings")
            return
        }
        val psk = config.manualHotspotPassphrase
        onStatus(ssid, null, "Waiting for Manual Hotspot ($ssid)...")
        Thread({
            val preStart = snapshotInterfaceNames()
            var candidate = findActiveSystemHotspotCandidate(preStart)
            val deadline = System.currentTimeMillis() + 10_000L
            while (candidate == null && running.get() && System.currentTimeMillis() < deadline) {
                runCatching { Thread.sleep(200L) }
                candidate = findActiveSystemHotspotCandidate(preStart)
            }
            val ip = candidate?.siteLocalIpv4 ?: findLocalHotspotIp(preStart, preferP2p = false)
            if (!running.get()) return@Thread
            if (ip == null) {
                onError("Manual hotspot '$ssid' interface/IP was not found; turn on Android Hotspot first")
                return@Thread
            }
            val ifaceName = candidate?.name
            val bssid = SoftApBssidPolicy.choose(
                staticOverride = null,
                shellMac = ifaceName?.let(::readSysfsMac),
                hardwareAddress = ifaceName?.let(::findMacForInterface),
                ipv6DerivedMac = P2pInterfaceBssid.read(ifaceName)
            ).ifBlank { findApMac(preStart) }
            val creds = WifiCreds(
                ssid = ssid,
                passphrase = psk,
                bssid = bssid,
                localIp = ip,
                securityMode = if (psk.isBlank()) Wireless.SecurityMode.OPEN else Wireless.SecurityMode.WPA2_PERSONAL,
                accessPointType = Wireless.AccessPointType.STATIC
            )
            currentCreds = creds
            val passPart = if (psk.isNotBlank()) " · Pass: $psk" else " · Open"
            onStatus(ssid, ip, "Manual Hotspot: $ssid$passPart")
        }, "OpenDrive-AA-ManualWait").apply {
            isDaemon = true
            start()
        }
    }

    @SuppressLint("MissingPermission")
    private fun startBluetoothRfcommServer() {
        if (aaListenersClosedForSession.get() || hasProjectionClient.get()) return
        val btMgr = appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter: BluetoothAdapter = btMgr?.adapter ?: return
        if (!adapter.isEnabled) return
        if (rfcommAcceptThread?.isAlive == true) return
        val gen = btAcceptGeneration.incrementAndGet()

        rfcommAcceptThread = Thread({
            while (running.get() && !hasProjectionClient.get() && !aaListenersClosedForSession.get() &&
                gen == btAcceptGeneration.get()
            ) {
                try {
                    val srv = adapter.listenUsingRfcommWithServiceRecord("AndroidAuto", AA_UUID)
                    synchronized(btListenerLock) {
                        if (!running.get() || aaListenersClosedForSession.get() || gen != btAcceptGeneration.get()) {
                            runCatching { srv.close() }
                            return@Thread
                        }
                        rfcommServerSocket = srv
                    }
                    AppLog.i("AndroidAutoWirelessManager: listening on BT RFCOMM AA UUID")
                    while (running.get() && !hasProjectionClient.get() && !aaListenersClosedForSession.get()) {
                        val sock = srv.accept() ?: continue
                        val prevSock = activeHandshakeSocket
                        val prevThread = activeHandshakeThread
                        if (prevSock != null && prevSock !== sock) {
                            handoffSettlingUntilMs = 0L
                            prevThread?.interrupt()
                            runCatching { prevSock.close() }
                        }
                        val handlerThread = Thread({
                            handleRfcommSocket(sock)
                        }, "OpenDrive-AA-WppHandshake-${sock.remoteDevice?.address ?: "unknown"}").apply {
                            isDaemon = true
                            start()
                        }
                        activeHandshakeThread = handlerThread
                    }
                } catch (e: Exception) {
                    if (running.get() && !aaListenersClosedForSession.get() && !hasProjectionClient.get()) {
                        AppLog.w("AndroidAutoWirelessManager: RFCOMM AA accept ended: ${e.message}")
                    }
                    break
                }
            }
        }, "OpenDrive-AA-BtServer").apply {
            isDaemon = true
            start()
        }
    }

    @SuppressLint("MissingPermission")
    private fun startHfpRfcommServer() {
        val btMgr = appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter: BluetoothAdapter = btMgr?.adapter ?: return
        if (!adapter.isEnabled) return
        if (hfpAcceptThread?.isAlive == true) return

        hfpAcceptThread = Thread({
            while (running.get()) {
                var server: BluetoothServerSocket? = null
                try {
                    server = adapter.listenUsingRfcommWithServiceRecord("Hands-Free Unit", HFP_UUID)
                    hfpServerSocket = server
                    AppLog.i("AndroidAutoWirelessManager: listening on BT RFCOMM HFP UUID")
                    while (running.get()) {
                        val sock = server.accept() ?: continue
                        Thread({ handleHfpSocket(sock) }, "OpenDrive-AA-HfpResponder").apply {
                            isDaemon = true
                            start()
                        }
                    }
                } catch (e: Exception) {
                    if (running.get()) {
                        AppLog.d("AndroidAutoWirelessManager: HFP listener stopped: ${e.message}")
                    }
                    break
                } finally {
                    runCatching { server?.close() }
                }
            }
        }, "OpenDrive-AA-HfpServer").apply {
            isDaemon = true
            start()
        }
    }

    private fun handleHfpSocket(socket: BluetoothSocket) {
        activeBtSockets.add(socket)
        try {
            val input = socket.inputStream
            val output = socket.outputStream
            val buf = ByteArray(1024)
            while (running.get() && socket.isConnected) {
                if (input.available() > 0) {
                    val read = input.read(buf)
                    if (read == -1) break
                    val cmd = String(buf, 0, read, Charsets.US_ASCII).trim()
                    when {
                        cmd.contains("AT+BRSF") -> {
                            output.write("+BRSF: 20\r\n".toByteArray(Charsets.US_ASCII))
                            output.write("OK\r\n".toByteArray(Charsets.US_ASCII))
                        }
                        cmd.contains("AT+CIND=?") -> {
                            output.write("+CIND: (\"service\",(0,1)),(\"call\",(0,1))\r\n".toByteArray(Charsets.US_ASCII))
                            output.write("OK\r\n".toByteArray(Charsets.US_ASCII))
                        }
                        cmd.contains("AT+CIND?") -> {
                            output.write("+CIND: 1,0\r\n".toByteArray(Charsets.US_ASCII))
                            output.write("OK\r\n".toByteArray(Charsets.US_ASCII))
                        }
                        else -> {
                            output.write("OK\r\n".toByteArray(Charsets.US_ASCII))
                        }
                    }
                    output.flush()
                }
                Thread.sleep(150L)
            }
        } catch (_: Exception) {
        } finally {
            activeBtSockets.remove(socket)
            runCatching { socket.close() }
        }
    }

    /**
     * Wakes bonded Android phones over HFP-AG (`0000111f`) and HSP-AG (`00001112`) rather than
     * connecting to `AA_UUID` as a client. Respects active calls and hands-free links, and keeps the
     * poke socket open across the incoming WPP handshake until `WifiInfoResponse` (Type 3) settles.
     */
    @SuppressLint("MissingPermission")
    private fun startBluetoothAutoPoke() {
        val btMgr = appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager ?: return
        val adapter = btMgr.adapter ?: return
        if (!adapter.isEnabled) return
        if (rfcommPokeThread?.isAlive == true) return

        rfcommPokeThread = Thread({
            try {
                Thread.sleep(1_200L)
            } catch (_: InterruptedException) {
                return@Thread
            }

            while (running.get() && !hasProjectionClient.get()) {
                val settling = SystemClock.elapsedRealtime() < handoffSettlingUntilMs
                val handshaking = rfcommSessionActive.get()
                val sessionUp = hasProjectionClient.get()
                if (!NativeHandoffPolicy.shouldPoke(settling, handshaking, sessionUp)) {
                    try {
                        Thread.sleep(1_500L)
                    } catch (_: InterruptedException) {
                        if (!running.get() || hasProjectionClient.get()) break
                    }
                    continue
                }

                // Wait briefly up to 4s for credentials so phone won't time out after connecting
                if (currentCreds == null) {
                    waitForCredentials(4_000L)
                }
                if (!running.get() || hasProjectionClient.get()) break

                val candidates = selectBluetoothCandidates(adapter)
                for (device in candidates) {
                    if (!running.get() || hasProjectionClient.get() || rfcommSessionActive.get() ||
                        SystemClock.elapsedRealtime() < handoffSettlingUntilMs
                    ) break
                    if (HandsFreeWakeEscalationPolicy.escalationSpent(
                            escalatedWakeAttempts.get(),
                            pokesSinceLastAccept
                        )
                    ) {
                        continue
                    }
                    val decision = BluetoothWakePolicy.wakeDecision(
                        handsFreeLink = BluetoothWakePolicy.HandsFreeLink.of(handsFreeLinkState(adapter)),
                        targetLink = BluetoothWakePolicy.TargetLink.of(isBluetoothDeviceConnectedNullable(device)),
                        userAsked = false
                    )
                    if (!decision.poke) {
                        val now = SystemClock.elapsedRealtime()
                        val standDownSince = handsFreeStandDownSince.getOrPut(device.address) { now }
                        val audioMode = runCatching {
                            (appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager)?.mode
                        }.getOrNull()
                        val escalate = HandsFreeWakeEscalationPolicy.shouldEscalate(
                            unitAllowsWake = true,
                            reason = decision.reason,
                            onAutoStartList = config.targetBluetoothAddress.equals(device.address, ignoreCase = true) ||
                                config.targetBluetoothAddress.isBlank(),
                            callActive = HandsFreeWakeEscalationPolicy.callMayBeActive(audioMode),
                            sessionInProgress = hasProjectionClient.get() || rfcommSessionActive.get() ||
                                SystemClock.elapsedRealtime() < handoffSettlingUntilMs,
                            standDownSinceMs = standDownSince,
                            lastEscalationMs = lastEscalatedWakeAtMs,
                            escalationsUsed = escalatedWakeAttempts.get(),
                            now = now,
                            userAsked = false
                        )
                        if (!escalate) {
                            if (!handsFreeSkipLogged) {
                                handsFreeSkipLogged = true
                                AppLog.i("AndroidAutoWirelessManager: Standing down wake poke for ${device.address} (${decision.reason}); preserving active HFP link")
                            }
                            continue
                        }
                        escalatedWakeAttempts.incrementAndGet()
                        lastEscalatedWakeAtMs = now
                    } else {
                        handsFreeStandDownSince.remove(device.address)
                    }
                    handsFreeSkipLogged = false

                    val bondReading = when {
                        !adapter.isEnabled -> BluetoothWakePolicy.BondReading.UNREADABLE
                        device.bondState == BluetoothDevice.BOND_BONDED -> BluetoothWakePolicy.BondReading.BONDED
                        else -> BluetoothWakePolicy.BondReading.NOT_BONDED
                    }
                    if (!BluetoothWakePolicy.mayPoke(bondReading)) continue

                    for (uuid in BluetoothWakePolicy.POKE_TARGETS) {
                        if (!running.get() || hasProjectionClient.get() || rfcommSessionActive.get()) break
                        var sock: BluetoothSocket? = null
                        try {
                            val profileName = BluetoothWakePolicy.profileName(uuid)
                            AppLog.i("AndroidAutoWirelessManager: Poking ${device.name ?: device.address} via $profileName")
                            sock = device.createRfcommSocketToServiceRecord(uuid)
                            if (!connectBluetoothSocketWithTimeout(sock, 3_500L)) {
                                runCatching { sock.close() }
                                continue
                            }
                            pokesSinceLastAccept++
                            activePokeSocket = sock
                            activeBtSockets.add(sock)
                            // Hold HFP/HSP link open through WPP handshake + Type 3 delivery
                            try {
                                Thread.sleep(15_000L)
                            } catch (_: InterruptedException) {
                            }
                            break
                        } catch (e: Exception) {
                            AppLog.d("AndroidAutoWirelessManager: Poke to ${device.address} ended: ${e.message}")
                        } finally {
                            sock?.let { s ->
                                if (activePokeSocket === s) activePokeSocket = null
                                activeBtSockets.remove(s)
                                runCatching { s.close() }
                            }
                        }
                    }
                }

                try {
                    Thread.sleep(15_000L)
                } catch (_: InterruptedException) {
                    if (!running.get() || hasProjectionClient.get()) break
                }
            }
        }, "OpenDrive-AA-BtPoke").apply {
            isDaemon = true
            start()
        }
    }

    @SuppressLint("MissingPermission")
    private fun handsFreeLinkState(adapter: BluetoothAdapter): Boolean? {
        if (!adapter.isEnabled) return false
        var readAny = false
        for (profile in intArrayOf(PROFILE_HEADSET_CLIENT, BluetoothProfile.HEADSET)) {
            val state = runCatching { adapter.getProfileConnectionState(profile) }.getOrNull() ?: continue
            readAny = true
            if (state == BluetoothProfile.STATE_CONNECTED) return true
        }
        return if (readAny) false else null
    }

    @SuppressLint("MissingPermission")
    private fun connectBluetoothSocketWithTimeout(socket: BluetoothSocket, timeoutMs: Long): Boolean {
        val done = CountDownLatch(1)
        var connected = false
        val connector = Thread({
            try {
                socket.connect()
                connected = true
            } catch (_: Exception) {
                connected = false
            } finally {
                done.countDown()
            }
        }, "OpenDrive-AA-BtConnect").apply {
            isDaemon = true
            start()
        }
        val finished = runCatching { done.await(timeoutMs, TimeUnit.MILLISECONDS) }.getOrDefault(false)
        if (!finished || !connected) {
            runCatching { socket.close() }
            runCatching { connector.interrupt() }
            return false
        }
        return true
    }

    @SuppressLint("MissingPermission")
    private fun selectBluetoothCandidates(adapter: BluetoothAdapter): List<BluetoothDevice> {
        val result = mutableListOf<BluetoothDevice>()
        val target = config.targetBluetoothAddress.trim()
        if (target.isNotBlank()) {
            runCatching { adapter.getRemoteDevice(target) }.getOrNull()?.let { result += it }
        }
        val bonded = runCatching { adapter.bondedDevices.orEmpty() }.getOrDefault(emptySet())
        val phones = bonded.filter { dev ->
            val cls = dev.bluetoothClass?.deviceClass
            cls == BluetoothClass.Device.PHONE_SMART || cls == null || cls == BluetoothClass.Device.Major.PHONE
        }.sortedWith(
            compareByDescending<BluetoothDevice> { isBluetoothDeviceConnectedNullable(it) == true }
                .thenBy { it.address }
        )
        for (phone in phones) {
            if (result.none { it.address.equals(phone.address, ignoreCase = true) }) {
                result += phone
            }
        }
        return result
    }

    private fun isBluetoothDeviceConnectedNullable(device: BluetoothDevice): Boolean? = runCatching {
        val method = BluetoothDevice::class.java.getMethod("isConnected")
        method.invoke(device) as? Boolean
    }.getOrNull()

    private fun handleRfcommSocket(socket: BluetoothSocket) {
        if (!rfcommSessionActive.compareAndSet(false, true)) {
            runCatching { socket.close() }
            return
        }
        activeHandshakeSocket = socket
        activeBtSockets.add(socket)
        pokesSinceLastAccept = 0
        handsFreeStandDownSince.clear()

        val inbound = LinkedBlockingQueue<WppFrame>()
        val readerClosed = AtomicBoolean(false)
        val wppSession = WppHandshakeSession(versionExchangeEnabled = true)
        var readerThread: Thread? = null

        try {
            socket.use { sock ->
                val input = DataInputStream(sock.inputStream)
                val output = sock.outputStream

                // Give flaky headunit RFCOMM TTY chips a moment before transmitting VersionRequest
                Thread.sleep(300L)

                readerThread = Thread({
                    try {
                        while (running.get() && sock.isConnected && !Thread.currentThread().isInterrupted) {
                            val header = ByteArray(WppFraming.HEADER_SIZE)
                            input.readFully(header)
                            val size = WppFraming.decodePayloadSize(header)
                            val type = WppFraming.decodeType(header)
                            val payload = ByteArray(size)
                            if (size > 0) input.readFully(payload)
                            inbound.offer(WppFrame(type, payload))
                        }
                    } catch (_: Exception) {
                    } finally {
                        readerClosed.set(true)
                    }
                }, "OpenDrive-AA-BtReader").apply {
                    isDaemon = true
                    start()
                }

                var stageEnteredAt = SystemClock.elapsedRealtime()

                fun runActions(actions: List<WppAction>, source: WppFrame?) {
                    for (action in actions) {
                        when (action) {
                            WppAction.SendVersionRequest -> {
                                val versionCreds = currentCreds ?: WifiCreds(
                                    ssid = "",
                                    passphrase = "",
                                    bssid = "",
                                    localIp = "0.0.0.0",
                                    channelType = if ((appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager)?.is5GHzBandSupported == true) {
                                        Wireless.WifiChannelType.CHANNELS_DUAL_BAND
                                    } else {
                                        Wireless.WifiChannelType.CHANNELS_24GHZ_ONLY
                                    }
                                )
                                sendWppFrame(output, WppMessageType.VERSION_REQUEST, buildVersionRequest(versionCreds))
                                stageEnteredAt = SystemClock.elapsedRealtime()
                            }
                            WppAction.SendStartRequest -> {
                                val activeCreds = currentCreds ?: continue
                                sendWppFrame(output, WppMessageType.START_REQUEST, buildStartRequest(activeCreds.localIp, AA_TCP_PORT))
                                stageEnteredAt = SystemClock.elapsedRealtime()
                            }
                            WppAction.SendInfoResponse -> {
                                // Brief pause so a phone already sitting on our Wi-Fi AP can connect
                                // over TCP before we send Type 3 (prevents redundant rejoin loops).
                                val settleDeadline = SystemClock.elapsedRealtime() + 1_000L
                                while (running.get() && !hasProjectionClient.get() &&
                                    SystemClock.elapsedRealtime() < settleDeadline
                                ) {
                                    Thread.sleep(50L)
                                }
                                if (hasProjectionClient.get()) {
                                    AppLog.i("AndroidAutoWirelessManager: TCP 5288 already connected; skipping WPP Type 3 to prevent Wi-Fi rejoin loop")
                                    wppSession.on(WppEvent.TcpSessionUp)
                                } else {
                                    val activeCreds = currentCreds ?: continue
                                    sendWppFrame(output, WppMessageType.INFO_RESPONSE, buildInfoResponse(activeCreds))
                                    handoffSettlingUntilMs = SystemClock.elapsedRealtime() + NativeHandoffPolicy.SETTLE_TIMEOUT_MS
                                    // Handoff credentials sent — now safe to release HFP-AG poke socket
                                    runCatching { activePokeSocket?.close() }
                                    activePokeSocket = null
                                    rfcommPokeThread?.interrupt()
                                    stageEnteredAt = SystemClock.elapsedRealtime()
                                }
                            }
                            WppAction.SendPingResponse -> {
                                sendWppFrame(output, WppMessageType.PING_RESPONSE, source?.payload ?: ByteArray(0))
                            }
                            WppAction.ExtendSettle -> {
                                handoffSettlingUntilMs = SystemClock.elapsedRealtime() + NativeHandoffPolicy.SETTLE_TIMEOUT_MS
                                stageEnteredAt = SystemClock.elapsedRealtime()
                            }
                            WppAction.CompleteSuccess -> {
                                handoffSettlingUntilMs = 0L
                                closeAaListenersForSession()
                            }
                            is WppAction.Fail -> {
                                AppLog.w("AndroidAutoWirelessManager: WPP handshake note: ${action.reason}")
                            }
                            WppAction.ResumePoke -> {
                                handoffSettlingUntilMs = 0L
                                startBluetoothAutoPoke()
                            }
                        }
                    }
                }

                runActions(wppSession.on(WppEvent.SocketReady), null)

                // Wait for credentials while servicing WPP version response / early pings / early info requests
                var credsDeliveredToSession = false
                val credDeadline = SystemClock.elapsedRealtime() + CREDENTIALS_WAIT_MS
                while (running.get() && !wppSession.isTerminal() && !hasProjectionClient.get()) {
                    val frame = inbound.poll(150L, TimeUnit.MILLISECONDS)
                    if (frame != null) {
                        val status = parseWppStatus(frame.type, frame.payload)
                        runActions(wppSession.on(WppEvent.MessageReceived(frame.type, status)), frame)
                        if (wppSession.isTerminal()) break
                    }

                    if (!credsDeliveredToSession && currentCreds != null && serverSocket != null) {
                        credsDeliveredToSession = true
                        runActions(wppSession.on(WppEvent.CredentialsReady), null)
                    } else if (!credsDeliveredToSession && SystemClock.elapsedRealtime() >= credDeadline) {
                        runActions(wppSession.on(WppEvent.CredentialsUnavailable), null)
                        break
                    }

                    if (hasProjectionClient.get()) {
                        runActions(wppSession.on(WppEvent.TcpSessionUp), null)
                        break
                    }

                    val stageLimit = wppSession.currentStageTimeoutMs()
                    if (stageLimit != null && SystemClock.elapsedRealtime() - stageEnteredAt >= stageLimit) {
                        val timeoutEvent = if (wppSession.stage == WppStage.SETTLING) {
                            WppEvent.SettleTimeout
                        } else {
                            WppEvent.StageTimeout
                        }
                        runActions(wppSession.on(timeoutEvent), null)
                    }

                    if (readerClosed.get() && inbound.isEmpty() && wppSession.stage != WppStage.SETTLING) {
                        break
                    }
                }
            }
        } catch (e: Exception) {
            if (running.get()) {
                AppLog.i("AndroidAutoWirelessManager: RFCOMM control ended: ${e.message ?: e.javaClass.simpleName}")
            }
        } finally {
            readerThread?.interrupt()
            if (activeHandshakeSocket === socket) {
                activeHandshakeSocket = null
            }
            rfcommSessionActive.set(false)
            activeBtSockets.remove(socket)
        }
    }

    private fun parseWppStatus(type: Int, payload: ByteArray): Int? = when (type) {
        WppMessageType.CONNECT_STATUS -> runCatching {
            val s = Wireless.WifiConnectStatus.parseFrom(payload)
            if (s.hasStatus()) s.status else null
        }.getOrNull()
        WppMessageType.START_RESPONSE -> runCatching {
            val s = Wireless.WifiStartResponse.parseFrom(payload)
            if (s.hasStatus()) s.status else null
        }.getOrNull()
        else -> null
    }

    private fun waitForCredentials(timeoutMs: Long): WifiCreds? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (running.get() && System.currentTimeMillis() < deadline) {
            currentCreds?.let { return it }
            try {
                Thread.sleep(150L)
            } catch (_: InterruptedException) {
                return currentCreds
            }
        }
        return currentCreds
    }

    private fun sendWppFrame(output: OutputStream, type: Int, payload: ByteArray) {
        output.write(WppFraming.encodeFrame(payload, type))
        output.flush()
    }

    private fun buildStartRequest(ip: String, port: Int): ByteArray =
        Wireless.WifiStartRequest.newBuilder()
            .setIpAddress(ip)
            .setPort(port)
            .setStartRequestReason(Wireless.StartRequestReason.START_REQUEST_REASON_USER_REQUEST)
            .build()
            .toByteArray()

    private fun buildVersionRequest(creds: WifiCreds): ByteArray =
        Wireless.WifiVersionRequest.newBuilder()
            .setMajor(4)
            .setMinor(2)
            .setSupportedWifiChannelType(creds.channelType)
            .setCarInfo(
                Wireless.WppCarInfo.newBuilder()
                    .setMake(config.vehicleMake)
                    .setModel(config.vehicleModel)
                    .setModelYear(config.vehicleYear)
                    .setVehicleId("opendrive-01")
                    .setHeadUnitMake(config.headUnitMake)
                    .setHeadUnitModel(config.headUnitModel)
                    .setHeadUnitSoftwareBuild("1")
                    .setHeadUnitSoftwareVersion("1.1.1")
                    .build()
            )
            .setWppInfo(
                Wireless.WifiProjectionProtocolInfo.newBuilder()
                    .setIpAddress(creds.localIp)
                    .setPort(AA_TCP_PORT)
                    .build()
            )
            .build()
            .toByteArray()

    private fun buildInfoResponse(creds: WifiCreds): ByteArray {
        val usableBssid = SoftApBssidPolicy.choose(
            staticOverride = null,
            shellMac = null,
            hardwareAddress = creds.bssid,
            ipv6DerivedMac = null
        )
        return Wireless.WifiInfoResponse.newBuilder()
            .setSsid(creds.ssid)
            .setKey(creds.passphrase)
            .setSecurityMode(creds.securityMode)
            .setAccessPointType(creds.accessPointType)
            .setBssid(usableBssid)
            .build()
            .toByteArray()
    }

    private fun awaitHotspotIp(preStartIfaces: Set<String>, preferP2p: Boolean, timeoutMs: Long): String? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (running.get() && System.currentTimeMillis() < deadline) {
            findLocalHotspotIp(preStartIfaces, preferP2p)?.let { return it }
            runCatching { Thread.sleep(150L) }
        }
        return findLocalHotspotIp(preStartIfaces, preferP2p)
    }

    private fun activeInterfaces(): List<NetworkInterface> = runCatching {
        NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
    }.getOrDefault(emptyList())

    private fun upstreamInterfaceNames(): Set<String> {
        val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return emptySet()
        @Suppress("DEPRECATION")
        return cm.allNetworks.mapNotNull { network ->
            cm.getLinkProperties(network)?.interfaceName
        }.toSet()
    }

    private fun firstSiteLocalIpv4(iface: NetworkInterface): String? {
        val addrs = iface.inetAddresses
        while (addrs.hasMoreElements()) {
            val addr = addrs.nextElement()
            if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress && addr.isSiteLocalAddress) {
                return addr.hostAddress
            }
        }
        return null
    }

    private fun snapshotInterfaceNames(): Set<String> = activeInterfaces().map { it.name }.toSet()

    private fun findIpv4ForInterface(name: String): String? = runCatching {
        val iface = NetworkInterface.getByName(name) ?: return@runCatching null
        if (!iface.isUp || iface.isLoopback) return@runCatching null
        val addrs = iface.inetAddresses
        while (addrs.hasMoreElements()) {
            val addr = addrs.nextElement()
            if (addr is Inet4Address && !addr.isLoopbackAddress) {
                return@runCatching addr.hostAddress
            }
        }
        null
    }.getOrNull()

    private fun readSysfsMac(ifaceName: String): String? = runCatching {
        File("/sys/class/net/$ifaceName/address").takeIf { it.canRead() }?.readText()?.trim()
    }.getOrNull()

    private fun findMacForInterface(name: String): String? = runCatching {
        val hw = NetworkInterface.getByName(name)?.hardwareAddress ?: return@runCatching null
        if (hw.isEmpty()) return@runCatching null
        hw.joinToString(":") { "%02x".format(it.toInt() and 0xff) }
    }.getOrNull()

    private fun findApMac(preStartIfaces: Set<String>): String {
        val interfaces = activeInterfaces()
        for (iface in interfaces) {
            if (!iface.isUp || iface.isLoopback) continue
            val n = iface.name.lowercase()
            if (n.startsWith("tun") || n.startsWith("rmnet") || n.startsWith("ccmni") || n.startsWith("seth_lte") || n.startsWith("dummy") || n.startsWith("apcli") || n.startsWith("sta")) continue
            val isPreferred = (preStartIfaces.isNotEmpty() && iface.name !in preStartIfaces) ||
                n.contains("ap") || n.contains("p2p") || n.contains("swlan") || n.contains("wlan")
            if (!isPreferred) continue
            val mac = SoftApBssidPolicy.choose(
                staticOverride = null,
                shellMac = readSysfsMac(iface.name),
                hardwareAddress = findMacForInterface(iface.name),
                ipv6DerivedMac = P2pInterfaceBssid.read(iface.name)
            )
            if (mac.isNotEmpty()) return mac
        }
        return ""
    }

    private fun findLocalHotspotIp(preStartIfaces: Set<String>, preferP2p: Boolean): String? {
        val apEnabled = isSystemWifiApEnabled()
        val interfaces = activeInterfaces()
        var fallbackAp: String? = null
        for (iface in interfaces) {
            if (!iface.isUp || iface.isLoopback) continue
            val n = iface.name.lowercase()
            if (n.startsWith("tun") || n.startsWith("rmnet") || n.startsWith("ccmni") ||
                n.startsWith("seth_lte") || n.startsWith("dummy") || n.startsWith("apcli") || n.startsWith("sta")
            ) continue
            val addrs = iface.inetAddresses
            while (addrs.hasMoreElements()) {
                val addr = addrs.nextElement()
                if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                    val host = addr.hostAddress ?: continue
                    val isNew = preStartIfaces.isNotEmpty() && iface.name !in preStartIfaces
                    when {
                        preferP2p && n.contains("p2p") -> return host
                        isNew && (n.contains("ap") || n.contains("p2p") || n.contains("swlan") || n.contains("wlan")) -> return host
                        n.contains("ap") || n.contains("swlan") || n.contains("softap") ||
                            (preferP2p && n.contains("p2p")) || host.startsWith("192.168.43.") ->
                            if (fallbackAp == null) fallbackAp = host
                        apEnabled && n.contains("wlan") ->
                            if (fallbackAp == null) fallbackAp = host
                    }
                }
            }
        }
        return fallbackAp
    }

    private fun p2pSecurityMode(group: WifiP2pGroup): Wireless.SecurityMode {
        if (Build.VERSION.SDK_INT < 36) return Wireless.SecurityMode.WPA2_PERSONAL
        return when (group.securityType) {
            WifiP2pGroup.SECURITY_TYPE_WPA3_SAE -> Wireless.SecurityMode.WPA3_PERSONAL
            WifiP2pGroup.SECURITY_TYPE_WPA3_COMPATIBILITY -> Wireless.SecurityMode.WPA2_WPA3_PERSONAL
            else -> Wireless.SecurityMode.WPA2_PERSONAL
        }
    }

    private fun mapSoftApSecurity(securityType: Int?): Wireless.SecurityMode {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || securityType == null) {
            return Wireless.SecurityMode.WPA2_PERSONAL
        }
        return when (securityType) {
            SoftApConfiguration.SECURITY_TYPE_OPEN -> Wireless.SecurityMode.OPEN
            SoftApConfiguration.SECURITY_TYPE_WPA3_SAE -> Wireless.SecurityMode.WPA3_PERSONAL
            SoftApConfiguration.SECURITY_TYPE_WPA3_SAE_TRANSITION -> Wireless.SecurityMode.WPA2_WPA3_PERSONAL
            else -> Wireless.SecurityMode.WPA2_PERSONAL
        }
    }

    private fun unquote(value: String?): String? {
        if (value == null) return null
        return if (value.length >= 2 && value.first() == '"' && value.last() == '"') {
            value.substring(1, value.length - 1)
        } else {
            value
        }
    }

    private data class TripleAndSec(
        val ssid: String,
        val psk: String,
        val bssid: String,
        val sec: Wireless.SecurityMode
    )

    companion object {
        const val AA_TCP_PORT = 5288
        const val DEFAULT_P2P_SSID = "DIRECT-OD-OpenDriveAA"
        const val DEFAULT_P2P_PASSPHRASE = "OpenDriveAA2026"
        const val WIFI_DIRECT_FALLBACK_MESSAGE =
            "Looks like something went wrong or this headunit doesn't support Wi-Fi Direct. Connect via local hotspot"
        private const val CREDENTIALS_WAIT_MS = 20_000L
        private const val PROFILE_HEADSET_CLIENT = 16
        private val AA_UUID = UUID.fromString("4de17a00-52cb-11e6-bdf4-0800200c9a66")
        private val HFP_UUID = UUID.fromString("0000111e-0000-1000-8000-00805f9b34fb")

        internal fun preferredP2pOperatingBands(supports5Ghz: Boolean): List<Int> =
            if (supports5Ghz) {
                listOf(WifiP2pConfig.GROUP_OWNER_BAND_5GHZ, WifiP2pConfig.GROUP_OWNER_BAND_2GHZ)
            } else {
                listOf(WifiP2pConfig.GROUP_OWNER_BAND_2GHZ)
            }

        internal fun p2pBandLabel(band: Int): String = when (band) {
            WifiP2pConfig.GROUP_OWNER_BAND_5GHZ -> "5 GHz"
            WifiP2pConfig.GROUP_OWNER_BAND_2GHZ -> "2.4 GHz"
            else -> "Auto"
        }
    }
}
