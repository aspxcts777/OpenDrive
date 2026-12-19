package com.andrerinas.openheadunit.connection.projection

import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.SystemClock
import com.andrerinas.openheadunit.connection.usb.UsbDeviceCompat
import com.andrerinas.openheadunit.utils.AppLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class StandardUsbProjectionConnection(
    usbMgr: UsbManager,
    device: UsbDevice
) : AbstractUsbProjectionConnection(usbMgr, device) {

    @Volatile private var usbDeviceConnected: UsbDeviceCompat? = null
    private var usbInterface: UsbInterface? = null
    @Volatile private var endpointIn: UsbEndpoint? = null
    @Volatile private var endpointOut: UsbEndpoint? = null

    private val internalBuffer = ByteArray(16384)
    private var internalBufferPos = 0
    private var internalBufferAvailable = 0

    override val type = ProjectionConnection.Type.USB
    override val outMaxPacketSize: Int get() = endpointOut?.maxPacketSize ?: 0
    override val isConnected: Boolean get() = usbDeviceConnected != null
    override val isSingleMessage: Boolean get() = false

    override suspend fun connect(): Boolean = withContext(Dispatchers.IO) {
        synchronized(stateLock) {
            disconnect()
            val conn = runCatching {
                if (usbMgr.hasPermission(device)) usbMgr.openDevice(device) else null
            }.getOrNull() ?: return@withContext false

            usbDeviceConnection = conn
            if (device.interfaceCount <= 0) {
                disconnect()
                return@withContext false
            }
            var claimedIface: UsbInterface? = null
            var chosenIn: UsbEndpoint? = null
            var chosenOut: UsbEndpoint? = null
            for (idx in 0 until device.interfaceCount) {
                val iface = device.getInterface(idx)
                val (inEp, outEp) = UsbDeviceCompat.selectEndpoints(iface)
                if (inEp != null && outEp != null) {
                    if (conn.claimInterface(iface, true)) {
                        claimedIface = iface
                        chosenIn = inEp
                        chosenOut = outEp
                        break
                    }
                }
            }
            if (claimedIface == null || chosenIn == null || chosenOut == null) {
                disconnect()
                return@withContext false
            }
            usbInterface = claimedIface
            endpointIn = chosenIn
            endpointOut = chosenOut
            usbDeviceConnected = UsbDeviceCompat(device)
            consecutiveReadErrors = 0
            firstErrorTimeMs = 0L
            lastSuccessTimeMs = SystemClock.elapsedRealtime()
            true
        }
    }

    override fun disconnect() {
        synchronized(stateLock) {
            val retiring = usbDeviceConnection
            endpointIn = null
            endpointOut = null
            val iface = usbInterface
            if (retiring != null && iface != null) {
                runCatching { retiring.releaseInterface(iface) }
            }
            runCatching { retiring?.close() }
            usbDeviceConnection = null
            usbInterface = null
            usbDeviceConnected = null
            internalBufferPos = 0
            internalBufferAvailable = 0
        }
    }

    override fun sendBlocking(buf: ByteArray, length: Int, timeout: Int): Int {
        val conn = usbDeviceConnection ?: return -1
        val ep = endpointOut ?: return -1
        return try {
            conn.bulkTransfer(ep, buf, length, timeout)
        } catch (e: Exception) {
            AppLog.e("USB write error: ${e.message}")
            -1
        }
    }

    private var consecutiveReadErrors = 0
    private var firstErrorTimeMs = 0L
    private var lastSuccessTimeMs = SystemClock.elapsedRealtime()

    override fun recvBlocking(buf: ByteArray, length: Int, timeout: Int, readFully: Boolean): Int {
        val conn = usbDeviceConnection ?: return -1
        val ep = endpointIn ?: return -1
        return try {
            var totalReturned = 0
            while (totalReturned < length) {
                if (internalBufferAvailable > 0) {
                    val toCopy = minOf(length - totalReturned, internalBufferAvailable)
                    System.arraycopy(internalBuffer, internalBufferPos, buf, totalReturned, toCopy)
                    internalBufferPos += toCopy
                    internalBufferAvailable -= toCopy
                    totalReturned += toCopy
                    if (totalReturned >= length || !readFully) break
                    continue
                }
                val read = try {
                    conn.bulkTransfer(ep, internalBuffer, internalBuffer.size, timeout)
                } catch (e: Exception) {
                    AppLog.e("USB read error: ${e.message}")
                    -1
                }
                if (read < 0) {
                    val stillPresent = runCatching {
                        usbMgr.deviceList.containsKey(device.deviceName)
                    }.getOrDefault(true)
                    if (!stillPresent) {
                        disconnect()
                        return -1
                    }
                    consecutiveReadErrors++
                    if (consecutiveReadErrors == 1) {
                        val gap = SystemClock.elapsedRealtime() - lastSuccessTimeMs
                        if (gap > 5_000L || firstErrorTimeMs == 0L) {
                            firstErrorTimeMs = SystemClock.elapsedRealtime()
                        }
                    }
                    // Normal USB bulkTransfer returns -1 on timeout; only tear down on sustained failure
                    // when no data moves across a long window (> 15s) or very short repeated zero-timeout loops.
                    val errorElapsedMs = SystemClock.elapsedRealtime() - firstErrorTimeMs
                    if (errorElapsedMs > 15_000L && SystemClock.elapsedRealtime() - lastSuccessTimeMs > 15_000L) {
                        disconnect()
                        return -1
                    }
                    return if (totalReturned > 0) totalReturned else -1
                }
                consecutiveReadErrors = 0
                firstErrorTimeMs = 0L
                lastSuccessTimeMs = SystemClock.elapsedRealtime()
                if (read == 0) return totalReturned
                internalBufferPos = 0
                internalBufferAvailable = read
            }
            totalReturned
        } catch (e: Exception) {
            AppLog.e("USB read exception: ${e.message}")
            -1
        }
    }
}
