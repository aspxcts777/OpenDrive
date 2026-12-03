package com.opendrive.androidauto

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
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
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Manages wireless Android Auto Native Mode (Bluetooth RFCOMM AA UUID handshake + Wi-Fi P2P /
 * LocalOnlyHotspot credentials + TCP 5288 projection server + mDNS `_aawireless._tcp`).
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
        val localIp: String
    )

    private val appContext = context.applicationContext
    private val running = AtomicBoolean(false)

    private var serverSocket: ServerSocket? = null
    private var tcpAcceptThread: Thread? = null
    private var rfcommServerSocket: BluetoothServerSocket? = null
    private var rfcommAcceptThread: Thread? = null
    private var rfcommPokeThread: Thread? = null

    private var nsdManager: NsdManager? = null
    private var nsdListener: NsdManager.RegistrationListener? = null
    private var localOnlyHotspot: WifiManager.LocalOnlyHotspotReservation? = null
    private var p2pManager: WifiP2pManager? = null
    private var p2pChannel: WifiP2pManager.Channel? = null

    @Volatile private var currentCreds: WifiCreds? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return
        startTcpServer()
        registerNsd()
        if (config.useWifiDirect) {
            startWifiP2pGroup()
        } else {
            startLocalOnlyHotspot()
        }
        startBluetoothRfcommServer()
        if (config.targetBluetoothAddress.isNotBlank()) {
            pokePairedDevice(config.targetBluetoothAddress)
        }
    }

    override fun close() {
        if (!running.compareAndSet(true, false)) return
        runCatching { rfcommServerSocket?.close() }
        rfcommServerSocket = null
        runCatching { serverSocket?.close() }
        serverSocket = null
        unregisterNsd()
        runCatching { localOnlyHotspot?.close() }
        localOnlyHotspot = null
        runCatching {
            val mgr = p2pManager
            val ch = p2pChannel
            if (mgr != null && ch != null) {
                mgr.removeGroup(ch, null)
            }
        }
        p2pManager = null
        p2pChannel = null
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
    private fun startWifiP2pGroup() {
        val mgr = appContext.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
        if (mgr == null) {
            startLocalOnlyHotspot()
            return
        }
        p2pManager = mgr
        val channel = mgr.initialize(appContext, Looper.getMainLooper(), null)
        p2pChannel = channel
        onStatus(null, null, "Creating Wi-Fi Direct group...")

        val callback = object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                requestP2pGroupInfo(mgr, channel)
            }

            override fun onFailure(reason: Int) {
                AppLog.w("AndroidAutoWirelessManager: Wi-Fi P2P createGroup failed ($reason), falling back to LocalOnlyHotspot")
                startLocalOnlyHotspot()
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val cfg = WifiP2pConfig.Builder()
                .setNetworkName("DIRECT-OD-OpenDriveAA")
                .setPassphrase("OpenDriveAA2026")
                .enablePersistentMode(false)
                .build()
            mgr.createGroup(channel, cfg, callback)
        } else {
            mgr.createGroup(channel, callback)
        }
    }

    @SuppressLint("MissingPermission")
    private fun requestP2pGroupInfo(mgr: WifiP2pManager, channel: WifiP2pManager.Channel) {
        mgr.requestGroupInfo(channel) { group: WifiP2pGroup? ->
            if (group != null && !group.networkName.isNullOrBlank() && !group.passphrase.isNullOrBlank()) {
                val ip = findLocalP2pOrHotspotIp() ?: "192.168.49.1"
                val creds = WifiCreds(
                    ssid = group.networkName,
                    passphrase = group.passphrase,
                    bssid = group.owner?.deviceAddress.orEmpty(),
                    localIp = ip
                )
                currentCreds = creds
                onStatus(creds.ssid, creds.localIp, "Wi-Fi Direct ready (${creds.ssid})")
            } else {
                startLocalOnlyHotspot()
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun startLocalOnlyHotspot() {
        val wifiMgr = appContext.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        if (wifiMgr == null) {
            onError("Wi-Fi service unavailable")
            return
        }
        onStatus(null, null, "Starting LocalOnlyHotspot...")
        wifiMgr.startLocalOnlyHotspot(object : WifiManager.LocalOnlyHotspotCallback() {
            override fun onStarted(reservation: WifiManager.LocalOnlyHotspotReservation) {
                localOnlyHotspot = reservation
                val ssid = reservation.softApConfiguration?.ssid ?: "OpenDriveAA"
                val psk = reservation.softApConfiguration?.passphrase ?: ""
                val bssid = reservation.softApConfiguration?.bssid?.toString().orEmpty()
                val ip = findLocalP2pOrHotspotIp() ?: "192.168.43.1"
                val creds = WifiCreds(ssid, psk, bssid, ip)
                currentCreds = creds
                onStatus(ssid, ip, "Hotspot ready ($ssid)")
            }

            override fun onFailed(reason: Int) {
                val fallbackIp = findLocalP2pOrHotspotIp()
                if (fallbackIp != null) {
                    currentCreds = WifiCreds("OpenDrive-LAN", "", "", fallbackIp)
                    onStatus("LAN", fallbackIp, "Listening on $fallbackIp:$AA_TCP_PORT")
                } else {
                    onError("Failed to start hotspot (reason=$reason)")
                }
            }
        }, null)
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

    @SuppressLint("MissingPermission")
    fun pokePairedDevice(address: String) {
        val btMgr = appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager ?: return
        val adapter = btMgr.adapter ?: return
        val device: BluetoothDevice = runCatching { adapter.getRemoteDevice(address) }.getOrNull() ?: return
        rfcommPokeThread = Thread({
            try {
                val sock = device.createRfcommSocketToServiceRecord(AA_UUID)
                sock.connect()
                handleRfcommSocket(sock)
            } catch (e: Exception) {
                AppLog.w("AndroidAutoWirelessManager: BT poke to $address failed: ${e.message}")
            }
        }, "OpenDrive-AA-BtPoke").apply {
            isDaemon = true
            start()
        }
    }

    private fun handleRfcommSocket(socket: BluetoothSocket) {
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
            .setSecurityMode(Wireless.SecurityMode.WPA2_PERSONAL)
            .setAccessPointType(Wireless.AccessPointType.DYNAMIC)
            .setBssid(creds.bssid)
            .build()
            .toByteArray()

    private fun findLocalP2pOrHotspotIp(): String? {
        val interfaces = runCatching { NetworkInterface.getNetworkInterfaces() }.getOrNull() ?: return null
        var fallback: String? = null
        while (interfaces.hasMoreElements()) {
            val iface = interfaces.nextElement()
            if (!iface.isUp || iface.isLoopback) continue
            val addrs = iface.inetAddresses
            while (addrs.hasMoreElements()) {
                val addr = addrs.nextElement()
                if (addr is Inet4Address && !addr.isLoopbackAddress) {
                    val host = addr.hostAddress ?: continue
                    if (iface.name.contains("p2p", ignoreCase = true) ||
                        iface.name.contains("ap", ignoreCase = true) ||
                        iface.name.contains("wlan", ignoreCase = true)
                    ) {
                        return host
                    }
                    if (fallback == null) fallback = host
                }
            }
        }
        return fallback
    }

    companion object {
        const val AA_TCP_PORT = 5288
        private val AA_UUID = UUID.fromString("4de17a00-52cb-11e6-bdf4-0800200c9a66")

        private const val WPP_TYPE_START_REQUEST = 1
        private const val WPP_TYPE_INFO_REQUEST = 2
        private const val WPP_TYPE_INFO_RESPONSE = 3
        private const val WPP_TYPE_VERSION_REQUEST = 4
        private const val WPP_TYPE_CONNECT_STATUS = 6
    }
}
