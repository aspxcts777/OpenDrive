package com.opendrive.androidauto

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.SoftApConfiguration
import android.net.wifi.WifiManager
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.andrerinas.openheadunit.aap.protocol.proto.Wireless
import com.andrerinas.openheadunit.utils.AppLog
import java.io.Closeable
import java.io.DataInputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Manages wireless Android Auto Native Mode (Bluetooth RFCOMM AA UUID handshake + Wi-Fi P2P /
 * LocalOnlyHotspot / Manual hotspot credentials + TCP 5288 projection server + mDNS `_aawireless._tcp`).
 *
 * Mirrors CarPlay's wireless bring-up: supports `WIFI_P2P` (5 GHz), `LOCAL_ONLY_HOTSPOT`, and
 * `MANUAL` hotspot modes, retries transient OS teardown races, waits for an active AP interface IP,
 * and automatically pokes bonded `PHONE_SMART` Bluetooth phones in addition to listening on RFCOMM.
 */
class AndroidAutoWirelessManager(
    context: Context,
    private val config: AndroidAutoAdapterConfig,
    private val onStatus: (ssid: String?, ip: String?, status: String) -> Unit,
    private val onClientConnected: (Socket) -> Unit,
    private val onError: (String) -> Unit
) : Closeable {

    data class WifiCreds(
        val ssid: String,
        val passphrase: String,
        val bssid: String,
        val localIp: String,
        val securityMode: Wireless.SecurityMode = Wireless.SecurityMode.WPA2_PERSONAL,
        val accessPointType: Wireless.AccessPointType = Wireless.AccessPointType.DYNAMIC
    )

    private val appContext = context.applicationContext
    private val running = AtomicBoolean(false)
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile private var serverSocket: ServerSocket? = null
    private var tcpAcceptThread: Thread? = null
    @Volatile private var rfcommServerSocket: BluetoothServerSocket? = null
    private var rfcommAcceptThread: Thread? = null
    private var rfcommPokeThread: Thread? = null
    private val activeBtSockets = CopyOnWriteArrayList<BluetoothSocket>()

    @Volatile private var nsdManager: NsdManager? = null
    @Volatile private var nsdListener: NsdManager.RegistrationListener? = null
    @Volatile private var localOnlyHotspot: WifiManager.LocalOnlyHotspotReservation? = null
    @Volatile private var multicastLock: WifiManager.MulticastLock? = null
    @Volatile private var wifiPerfLock: WifiManager.WifiLock? = null
    @Volatile private var wifiLowLatencyLock: WifiManager.WifiLock? = null
    @Volatile private var p2pManager: WifiP2pManager? = null
    @Volatile private var p2pChannel: WifiP2pManager.Channel? = null

    @Volatile private var currentCreds: WifiCreds? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return
        val preStartIfaces = snapshotInterfaceNames()
        acquireMulticastLock()
        acquireWifiPerformanceLocks()
        startTcpServer()
        registerNsd()
        when (config.hotspotMode) {
            AndroidAutoHotspotMode.WIFI_P2P -> startWifiP2pGroup(preStartIfaces)
            AndroidAutoHotspotMode.LOCAL_ONLY_HOTSPOT -> startLocalOnlyHotspot(preStartIfaces)
            AndroidAutoHotspotMode.MANUAL -> startManualHotspot()
        }
        startBluetoothRfcommServer()
        startBluetoothAutoPoke()
    }

    override fun close() {
        if (!running.compareAndSet(true, false)) return
        mainHandler.removeCallbacksAndMessages(null)
        runCatching { rfcommServerSocket?.close() }
        rfcommServerSocket = null
        activeBtSockets.forEach { sock -> runCatching { sock.close() } }
        activeBtSockets.clear()
        rfcommAcceptThread?.interrupt()
        rfcommPokeThread?.interrupt()
        tcpAcceptThread?.interrupt()
        runCatching { serverSocket?.close() }
        serverSocket = null
        unregisterNsd()
        runCatching { wifiLowLatencyLock?.let { if (it.isHeld) it.release() } }
        wifiLowLatencyLock = null
        runCatching { wifiPerfLock?.let { if (it.isHeld) it.release() } }
        wifiPerfLock = null
        runCatching { multicastLock?.let { if (it.isHeld) it.release() } }
        multicastLock = null
        runCatching { localOnlyHotspot?.close() }
        localOnlyHotspot = null
        runCatching {
            val mgr = p2pManager
            val ch = p2pChannel
            if (mgr != null && ch != null) {
                mgr.removeGroup(ch, null)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                ch?.close()
            }
        }
        p2pManager = null
        p2pChannel = null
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

    fun awaitClosed(timeoutMillis: Long) {
        val deadline = System.currentTimeMillis() + timeoutMillis.coerceAtLeast(0L)
        listOf(rfcommPokeThread, rfcommAcceptThread, tcpAcceptThread).forEach { thread ->
            val remaining = (deadline - System.currentTimeMillis()).coerceAtLeast(1L)
            if (thread != null && thread.isAlive && Thread.currentThread() !== thread) {
                runCatching { thread.join(remaining) }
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
                AppLog.i("AndroidAutoWirelessManager: listening on TCP port $AA_TCP_PORT")
                while (running.get() && !ss.isClosed) {
                    val client = ss.accept()
                    AppLog.i("AndroidAutoWirelessManager: accepted projection socket from ${client.inetAddress?.hostAddress}")
                    onClientConnected(client)
                }
            } catch (e: Exception) {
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

    @SuppressLint("MissingPermission")
    private fun startWifiP2pGroup(preStartIfaces: Set<String>) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            AppLog.i("AndroidAutoWirelessManager: Wi-Fi P2P custom passphrase requires API 29+, using LocalOnlyHotspot")
            startLocalOnlyHotspot(preStartIfaces)
            return
        }
        val mgr = appContext.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
        if (mgr == null) {
            startLocalOnlyHotspot(preStartIfaces)
            return
        }
        p2pManager = mgr
        val channel = mgr.initialize(appContext, Looper.getMainLooper(), null)
        p2pChannel = channel
        onStatus(null, null, "Starting Wi-Fi Direct Hotspot...")

        Thread({
            if (!running.get()) return@Thread
            clearExistingP2pGroup(mgr, channel)
            val attemptCreate = object : Runnable {
                var retries = 0
                override fun run() {
                    if (!running.get()) return
                    val callback = object : WifiP2pManager.ActionListener {
                        override fun onSuccess() {
                            if (!running.get()) return
                            awaitP2pGroupReady(mgr, channel, preStartIfaces)
                        }

                        override fun onFailure(reason: Int) {
                            if (!running.get()) return
                            if ((reason == WifiP2pManager.BUSY || reason == WifiP2pManager.ERROR) && retries < 3) {
                                retries += 1
                                AppLog.w("AndroidAutoWirelessManager: Wi-Fi P2P createGroup failed ($reason), retrying ($retries/3)")
                                runCatching { mgr.removeGroup(channel, null) }
                                mainHandler.postDelayed({ run() }, 500L * retries)
                            } else {
                                AppLog.w("AndroidAutoWirelessManager: Wi-Fi P2P createGroup failed ($reason), falling back to LocalOnlyHotspot")
                                startLocalOnlyHotspot(preStartIfaces)
                            }
                        }
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        val cfg = WifiP2pConfig.Builder()
                            .setNetworkName(DEFAULT_P2P_SSID)
                            .setPassphrase(DEFAULT_P2P_PASSPHRASE)
                            .setGroupOperatingBand(WifiP2pConfig.GROUP_OWNER_BAND_5GHZ)
                            .enablePersistentMode(false)
                            .build()
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                            cfg.groupOwnerIntent = WifiP2pConfig.GROUP_OWNER_INTENT_MAX
                        }
                        runCatching { mgr.createGroup(channel, cfg, callback) }.onFailure {
                            AppLog.w("AndroidAutoWirelessManager: createGroup threw ${it.message}, falling back to LocalOnlyHotspot")
                            startLocalOnlyHotspot(preStartIfaces)
                        }
                    } else {
                        startLocalOnlyHotspot(preStartIfaces)
                    }
                }
            }
            mainHandler.post(attemptCreate)
        }, "OpenDrive-AA-P2pSetup").apply {
            isDaemon = true
            start()
        }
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
            val removeLatch = CountDownLatch(1)
            runCatching {
                mgr.removeGroup(channel, object : WifiP2pManager.ActionListener {
                    override fun onSuccess() { removeLatch.countDown() }
                    override fun onFailure(reason: Int) { removeLatch.countDown() }
                })
            }.onFailure { removeLatch.countDown() }
            runCatching { removeLatch.await(1_500L, TimeUnit.MILLISECONDS) }
            runCatching { Thread.sleep(350L) }
        }
    }

    @SuppressLint("MissingPermission")
    private fun awaitP2pGroupReady(
        mgr: WifiP2pManager,
        channel: WifiP2pManager.Channel,
        preStartIfaces: Set<String>
    ) {
        Thread({
            val deadline = System.currentTimeMillis() + 12_000L
            while (running.get() && System.currentTimeMillis() < deadline) {
                val latch = CountDownLatch(1)
                var group: WifiP2pGroup? = null
                runCatching {
                    mgr.requestGroupInfo(channel) { g ->
                        group = g
                        latch.countDown()
                    }
                }.onFailure { latch.countDown() }
                runCatching { latch.await(600L, TimeUnit.MILLISECONDS) }

                val g = group
                if (g != null && !g.networkName.isNullOrBlank()) {
                    val ssid = g.networkName
                    val psk = g.passphrase?.takeIf { it.isNotBlank() } ?: DEFAULT_P2P_PASSPHRASE
                    val ifaceName = runCatching { g.`interface` }.getOrNull()
                    val ip = (ifaceName?.let(::findIpv4ForInterface))
                        ?: findLocalHotspotIp(preStartIfaces, preferP2p = true)
                    if (ip != null) {
                        val bssid = (ifaceName?.let(::findMacForInterface))
                            ?: g.owner?.deviceAddress?.takeIf { it.isNotBlank() }
                            ?: ""
                        val creds = WifiCreds(
                            ssid = ssid,
                            passphrase = psk,
                            bssid = bssid,
                            localIp = ip,
                            securityMode = p2pSecurityMode(g),
                            accessPointType = Wireless.AccessPointType.DYNAMIC
                        )
                        currentCreds = creds
                        onStatus(creds.ssid, creds.localIp, "Wi-Fi Direct: ${creds.ssid} · Pass: ${creds.passphrase}")
                        return@Thread
                    }
                }
                runCatching { Thread.sleep(250L) }
            }
            if (running.get()) {
                AppLog.w("AndroidAutoWirelessManager: Wi-Fi Direct group did not yield an IP, falling back to LocalOnlyHotspot")
                runCatching { mgr.removeGroup(channel, null) }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                    runCatching { channel.close() }
                }
                p2pChannel = null
                startLocalOnlyHotspot(preStartIfaces)
            }
        }, "OpenDrive-AA-P2pWait").apply {
            isDaemon = true
            start()
        }
    }

    @SuppressLint("MissingPermission")
    private fun startLocalOnlyHotspot(preStartIfaces: Set<String>, attempt: Int = 0) {
        if (!running.get()) return
        val wifiMgr = appContext.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        if (wifiMgr == null) {
            onError("Wi-Fi service unavailable")
            return
        }
        onStatus(null, null, "Starting LocalOnlyHotspot...")
        wifiMgr.startLocalOnlyHotspot(object : WifiManager.LocalOnlyHotspotCallback() {
            override fun onStarted(reservation: WifiManager.LocalOnlyHotspotReservation) {
                if (!running.get()) {
                    runCatching { reservation.close() }
                    return
                }
                localOnlyHotspot = reservation
                runCatching {
                    val lock = wifiMgr.createMulticastLock("opendrive-aa-mdns").apply {
                        setReferenceCounted(false)
                        acquire()
                    }
                    multicastLock = lock
                }
                val (ssid, psk, bssid, secMode) = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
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
                Thread({
                    val ip = awaitHotspotIp(preStartIfaces, preferP2p = false, timeoutMs = 4_000L) ?: "192.168.43.1"
                    if (!running.get()) return@Thread
                    val resolvedBssid = bssid.ifBlank { findApMac(preStartIfaces) }
                    val creds = WifiCreds(
                        ssid = ssid,
                        passphrase = psk,
                        bssid = resolvedBssid,
                        localIp = ip,
                        securityMode = secMode,
                        accessPointType = Wireless.AccessPointType.DYNAMIC
                    )
                    currentCreds = creds
                    val passPart = if (psk.isNotBlank()) " · Pass: $psk" else " · Open"
                    onStatus(ssid, ip, "LocalOnlyHotspot: $ssid$passPart")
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
                        bssid = "",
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
        }, mainHandler)
    }

    private fun startWifiP2pGroupFallback(preStartIfaces: Set<String>) {
        // Avoid infinite fallback ping-pong if Wi-Fi P2P also fails
        if (p2pManager != null) {
            onError("Could not start Wi-Fi P2P or Local Hotspot. Ensure Wi-Fi and Location are enabled.")
            return
        }
        startWifiP2pGroup(preStartIfaces)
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
            val ip = awaitHotspotIp(emptySet(), preferP2p = false, timeoutMs = 10_000L)
            if (!running.get()) return@Thread
            if (ip == null) {
                onError("Manual hotspot '$ssid' interface/IP was not found; turn on Android Hotspot first")
                return@Thread
            }
            val creds = WifiCreds(
                ssid = ssid,
                passphrase = psk,
                bssid = findApMac(emptySet()),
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
        val btMgr = appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter: BluetoothAdapter = btMgr?.adapter ?: return
        if (!adapter.isEnabled) return

        rfcommAcceptThread = Thread({
            while (running.get()) {
                try {
                    val srv = adapter.listenUsingRfcommWithServiceRecord("AndroidAuto", AA_UUID)
                    rfcommServerSocket = srv
                    AppLog.i("AndroidAutoWirelessManager: listening on BT RFCOMM AA UUID")
                    val sock = srv.accept()
                    runCatching { srv.close() }
                    handleRfcommSocket(sock)
                } catch (e: Exception) {
                    if (running.get()) {
                        AppLog.w("AndroidAutoWirelessManager: RFCOMM accept ended: ${e.message}")
                    }
                    break
                }
            }
        }, "OpenDrive-AA-BtServer").apply {
            isDaemon = true
            start()
        }
    }

    /**
     * Matches CarPlay's automatic Bluetooth bring-up: pokes the configured target MAC (if any) and
     * all bonded `PHONE_SMART` devices so paired phones launch wireless Android Auto automatically.
     */
    @SuppressLint("MissingPermission")
    private fun startBluetoothAutoPoke() {
        val btMgr = appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager ?: return
        val adapter = btMgr.adapter ?: return
        if (!adapter.isEnabled) return

        rfcommPokeThread = Thread({
            // Wait briefly for hotspot credentials before initiating Bluetooth AA handshake.
            waitForCredentials(12_000L)
            if (!running.get()) return@Thread

            val candidates = selectBluetoothCandidates(adapter)
            for (device in candidates) {
                if (!running.get()) break
                var sock: BluetoothSocket? = null
                try {
                    AppLog.i("AndroidAutoWirelessManager: poking Bluetooth AA UUID on ${device.name ?: device.address} (${device.address})")
                    sock = device.createRfcommSocketToServiceRecord(AA_UUID)
                    activeBtSockets.add(sock)
                    sock.connect()
                    handleRfcommSocket(sock)
                } catch (e: Exception) {
                    sock?.let { s ->
                        activeBtSockets.remove(s)
                        runCatching { s.close() }
                    }
                    AppLog.w("AndroidAutoWirelessManager: BT poke to ${device.address} failed: ${e.message}")
                }
            }
        }, "OpenDrive-AA-BtPoke").apply {
            isDaemon = true
            start()
        }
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
            compareByDescending<BluetoothDevice> { isBluetoothDeviceConnected(it) }
                .thenBy { it.address }
        )
        for (phone in phones) {
            if (result.none { it.address.equals(phone.address, ignoreCase = true) }) {
                result += phone
            }
        }
        return result
    }

    private fun isBluetoothDeviceConnected(device: BluetoothDevice): Boolean = runCatching {
        val method = BluetoothDevice::class.java.getMethod("isConnected")
        method.invoke(device) as? Boolean == true
    }.getOrDefault(false)

    private fun handleRfcommSocket(socket: BluetoothSocket) {
        activeBtSockets.add(socket)
        try {
            socket.use { sock ->
                val input = DataInputStream(sock.inputStream)
                val output = sock.outputStream

                val creds = waitForCredentials(15_000L) ?: return
                sendWppFrame(output, WPP_TYPE_START_REQUEST, buildStartRequest(creds.localIp, AA_TCP_PORT))
                sendWppFrame(output, WPP_TYPE_VERSION_REQUEST, buildVersionRequest(creds.localIp))

                while (running.get() && sock.isConnected) {
                    val header = ByteArray(4)
                    input.readFully(header)
                    val size = ((header[0].toInt() and 0xFF) shl 8) or (header[1].toInt() and 0xFF)
                    val type = ((header[2].toInt() and 0xFF) shl 8) or (header[3].toInt() and 0xFF)
                    val payload = ByteArray(size)
                    if (size > 0) input.readFully(payload)

                    when (type) {
                        WPP_TYPE_INFO_REQUEST -> {
                            val activeCreds = currentCreds ?: creds
                            sendWppFrame(output, WPP_TYPE_INFO_RESPONSE, buildInfoResponse(activeCreds))
                            sendWppFrame(output, WPP_TYPE_START_REQUEST, buildStartRequest(activeCreds.localIp, AA_TCP_PORT))
                        }
                        WPP_TYPE_CONNECT_STATUS -> {
                            val status = runCatching { Wireless.WifiConnectStatus.parseFrom(payload) }.getOrNull()
                            AppLog.i("AndroidAutoWirelessManager: phone WifiConnectStatus=${status?.status}")
                        }
                    }
                }
            }
        } catch (e: Exception) {
            if (running.get()) {
                AppLog.i("AndroidAutoWirelessManager: RFCOMM control connection ended: ${e.message ?: e.javaClass.simpleName}")
            }
        } finally {
            activeBtSockets.remove(socket)
        }
    }

    private fun waitForCredentials(timeoutMs: Long): WifiCreds? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (running.get() && System.currentTimeMillis() < deadline) {
            currentCreds?.let { return it }
            runCatching { Thread.sleep(150) }
        }
        return currentCreds
    }

    private fun sendWppFrame(output: OutputStream, type: Int, payload: ByteArray) {
        val frame = ByteArray(4 + payload.size)
        frame[0] = ((payload.size shr 8) and 0xFF).toByte()
        frame[1] = (payload.size and 0xFF).toByte()
        frame[2] = ((type shr 8) and 0xFF).toByte()
        frame[3] = (type and 0xFF).toByte()
        payload.copyInto(frame, 4)
        output.write(frame)
        output.flush()
    }

    private fun buildStartRequest(ip: String, port: Int): ByteArray =
        Wireless.WifiStartRequest.newBuilder()
            .setIpAddress(ip)
            .setPort(port)
            .setStartRequestReason(Wireless.StartRequestReason.START_REQUEST_REASON_USER_REQUEST)
            .build()
            .toByteArray()

    private fun buildVersionRequest(ip: String): ByteArray =
        Wireless.WifiVersionRequest.newBuilder()
            .setMajor(4)
            .setMinor(2)
            .setCarInfo(
                Wireless.WppCarInfo.newBuilder()
                    .setMake(config.vehicleMake)
                    .setModel(config.vehicleModel)
                    .setModelYear(config.vehicleYear)
                    .setVehicleId("opendrive-01")
                    .setHeadUnitMake(config.headUnitMake)
                    .setHeadUnitModel(config.headUnitModel)
                    .setHeadUnitSoftwareBuild("1")
                    .setHeadUnitSoftwareVersion("0.1.0")
                    .build()
            )
            .setWppInfo(
                Wireless.WifiProjectionProtocolInfo.newBuilder()
                    .setIpAddress(ip)
                    .setPort(AA_TCP_PORT)
                    .build()
            )
            .build()
            .toByteArray()

    private fun buildInfoResponse(creds: WifiCreds): ByteArray =
        Wireless.WifiInfoResponse.newBuilder()
            .setSsid(creds.ssid)
            .setKey(creds.passphrase)
            .setSecurityMode(creds.securityMode)
            .setAccessPointType(creds.accessPointType)
            .setBssid(creds.bssid)
            .build()
            .toByteArray()

    private fun awaitHotspotIp(preStartIfaces: Set<String>, preferP2p: Boolean, timeoutMs: Long): String? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (running.get() && System.currentTimeMillis() < deadline) {
            findLocalHotspotIp(preStartIfaces, preferP2p)?.let { return it }
            runCatching { Thread.sleep(150L) }
        }
        return findLocalHotspotIp(preStartIfaces, preferP2p)
    }

    private fun snapshotInterfaceNames(): Set<String> = runCatching {
        val names = mutableSetOf<String>()
        val ifaces = NetworkInterface.getNetworkInterfaces()
        while (ifaces.hasMoreElements()) {
            names += ifaces.nextElement().name
        }
        names
    }.getOrDefault(emptySet())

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

    private fun findMacForInterface(name: String): String? = runCatching {
        val hw = NetworkInterface.getByName(name)?.hardwareAddress ?: return@runCatching null
        if (hw.isEmpty()) return@runCatching null
        hw.joinToString(":") { "%02x".format(it.toInt() and 0xff) }
    }.getOrNull()

    private fun findApMac(preStartIfaces: Set<String>): String {
        val candidates = runCatching {
            NetworkInterface.getNetworkInterfaces().toList()
        }.getOrDefault(emptyList())
        val preferred = candidates.firstOrNull { iface ->
            val n = iface.name.lowercase()
            iface.isUp && !iface.isLoopback && iface.hardwareAddress != null &&
                ((preStartIfaces.isNotEmpty() && iface.name !in preStartIfaces) ||
                    n.contains("ap") || n.contains("p2p") || n.contains("swlan"))
        } ?: candidates.firstOrNull { iface ->
            iface.isUp && !iface.isLoopback && iface.hardwareAddress != null &&
                iface.name.contains("wlan", ignoreCase = true)
        }
        return preferred?.hardwareAddress?.joinToString(":") { "%02x".format(it.toInt() and 0xff) }.orEmpty()
    }

    private fun findLocalHotspotIp(preStartIfaces: Set<String>, preferP2p: Boolean): String? {
        val interfaces = runCatching { NetworkInterface.getNetworkInterfaces().toList() }.getOrNull() ?: return null
        var fallbackAp: String? = null
        var fallbackWlan: String? = null
        var fallbackOther: String? = null
        for (iface in interfaces) {
            if (!iface.isUp || iface.isLoopback) continue
            val n = iface.name.lowercase()
            if (n.startsWith("tun") || n.startsWith("rmnet") || n.startsWith("dummy")) continue
            val addrs = iface.inetAddresses
            while (addrs.hasMoreElements()) {
                val addr = addrs.nextElement()
                if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                    val host = addr.hostAddress ?: continue
                    val isNew = preStartIfaces.isNotEmpty() && iface.name !in preStartIfaces
                    when {
                        preferP2p && n.contains("p2p") -> return host
                        isNew && (n.contains("ap") || n.contains("p2p") || n.contains("swlan") || n.contains("wlan")) -> return host
                        n.contains("ap") || n.contains("swlan") || n.contains("p2p") -> if (fallbackAp == null) fallbackAp = host
                        n.contains("wlan") -> if (fallbackWlan == null) fallbackWlan = host
                        else -> if (fallbackOther == null) fallbackOther = host
                    }
                }
            }
        }
        return fallbackAp ?: fallbackWlan ?: fallbackOther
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
        private val AA_UUID = UUID.fromString("4de17a00-52cb-11e6-bdf4-0800200c9a66")

        private const val WPP_TYPE_START_REQUEST = 1
        private const val WPP_TYPE_INFO_REQUEST = 2
        private const val WPP_TYPE_INFO_RESPONSE = 3
        private const val WPP_TYPE_VERSION_REQUEST = 4
        private const val WPP_TYPE_CONNECT_STATUS = 6
    }
}
