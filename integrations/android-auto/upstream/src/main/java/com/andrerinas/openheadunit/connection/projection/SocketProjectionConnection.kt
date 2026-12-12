package com.andrerinas.openheadunit.connection.projection

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import com.andrerinas.openheadunit.utils.AppLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException

class SocketProjectionConnection(
    private val ip: String,
    private val port: Int,
    private val context: Context
) : ProjectionConnection {

    private var output: OutputStream? = null
    private var input: DataInputStream? = null
    private var transport: Socket = Socket()
    @Volatile private var transportBroken = false

    constructor(socket: Socket, context: Context) : this(
        socket.inetAddress?.hostAddress.orEmpty(),
        socket.port,
        context
    ) {
        this.transport = socket
        if (socket.isConnected && !socket.isClosed) {
            runCatching {
                socket.soTimeout = 10_000
                applyLowLatencySocketOptions()
                input = DataInputStream(socket.getInputStream())
                output = socket.getOutputStream()
            }.onFailure {
                AppLog.e("Failed to initialize accepted socket streams", it)
                transportBroken = true
                disconnect()
            }
        } else {
            transportBroken = true
        }
    }

    override val type = ProjectionConnection.Type.WIFI
    override val isConnected: Boolean get() = transport.isConnected && !transport.isClosed && !transportBroken
    override val isSingleMessage: Boolean get() = false

    override suspend fun connect(): Boolean = withContext(Dispatchers.IO) {
        val targetIp = ip.trim()
        try {
            if (!transport.isConnected) {
                if (LoopbackBindPolicy.needsNetworkBinding(targetIp)) {
                    bindWifiNetworkIfAvailable()
                }
                applyLowLatencySocketOptions()
                transport.connect(InetSocketAddress(targetIp, port), 5000)
            }
            transport.soTimeout = 10000
            applyLowLatencySocketOptions()
            input = DataInputStream(transport.getInputStream())
            output = transport.getOutputStream()
            true
        } catch (e: IOException) {
            AppLog.e("Socket connect failed ($targetIp:$port)", e)
            false
        }
    }

    private fun bindWifiNetworkIfAvailable() {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val wifiNet: Network? = cm.allNetworks.firstOrNull { net ->
            cm.getNetworkCapabilities(net)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        }
        if (wifiNet != null) {
            runCatching { wifiNet.bindSocket(transport) }
        }
    }

    override fun disconnect() {
        runCatching { transport.close() }
        input = null
        output = null
    }

    override fun sendBlocking(buf: ByteArray, length: Int, timeout: Int): Int {
        val out = output ?: return -1
        return try {
            out.write(buf, 0, length)
            out.flush()
            length
        } catch (e: SocketException) {
            transportBroken = true
            disconnect()
            -1
        } catch (e: IOException) {
            AppLog.e("Socket write error", e)
            transportBroken = true
            disconnect()
            -1
        }
    }

    override fun recvBlocking(buf: ByteArray, length: Int, timeout: Int, readFully: Boolean): Int {
        val inp = input ?: return -1
        return try {
            runCatching { transport.soTimeout = timeout }
            if (readFully) {
                inp.readFully(buf, 0, length)
                length
            } else {
                val count = inp.read(buf, 0, length)
                if (count < 0) {
                    transportBroken = true
                    disconnect()
                }
                count
            }
        } catch (_: SocketTimeoutException) {
            0
        } catch (e: SocketException) {
            transportBroken = true
            disconnect()
            -1
        } catch (_: IOException) {
            transportBroken = true
            disconnect()
            -1
        }
    }

    private fun applyLowLatencySocketOptions() {
        runCatching { transport.tcpNoDelay = true }
        runCatching { transport.keepAlive = true }
        runCatching { transport.reuseAddress = true }
        runCatching { transport.trafficClass = 0x10 }
        runCatching { transport.receiveBufferSize = 256 * 1024 }
        runCatching { transport.sendBufferSize = 256 * 1024 }
    }
}
