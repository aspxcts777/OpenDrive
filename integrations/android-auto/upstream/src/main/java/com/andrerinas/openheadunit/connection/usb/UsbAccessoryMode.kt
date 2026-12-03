package com.andrerinas.openheadunit.connection.usb

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbManager
import com.andrerinas.openheadunit.utils.AppLog
import com.andrerinas.openheadunit.utils.Utils

class UsbAccessoryMode(private val usbMgr: UsbManager) {
    fun connectAndSwitch(device: UsbDevice): Boolean {
        val connection = try {
            usbMgr.openDevice(device)
        } catch (e: Throwable) {
            AppLog.e(e)
            return false
        } ?: run {
            AppLog.e("UsbAccessoryMode: Cannot open device")
            return false
        }

        return try {
            performSwitch(connection)
        } finally {
            runCatching { connection.close() }
        }
    }

    private fun performSwitch(connection: UsbDeviceConnection): Boolean {
        val buffer = ByteArray(2)
        var len = connection.controlTransfer(
            UsbConstants.USB_DIR_IN or UsbConstants.USB_TYPE_VENDOR,
            ACC_REQ_GET_PROTOCOL,
            0,
            0,
            buffer,
            2,
            USB_TIMEOUT_IN_MS
        )
        if (len != 2) {
            AppLog.w("UsbAccessoryMode: AOA GET_PROTOCOL failed (len=$len)")
            return false
        }
        val accVer = Utils.getAccVersion(buffer)
        AppLog.i("UsbAccessoryMode: AOA protocol version $accVer")
        if (accVer < 1) return false

        if (!sendString(connection, ACC_IDX_MAN, MANUFACTURER) ||
            !sendString(connection, ACC_IDX_MOD, MODEL) ||
            !sendString(connection, ACC_IDX_DES, DESCRIPTION) ||
            !sendString(connection, ACC_IDX_VER, VERSION) ||
            !sendString(connection, ACC_IDX_URI, URI) ||
            !sendString(connection, ACC_IDX_SER, SERIAL)
        ) {
            return false
        }

        len = connection.controlTransfer(
            UsbConstants.USB_TYPE_VENDOR,
            ACC_REQ_START,
            0,
            0,
            byteArrayOf(),
            0,
            USB_TIMEOUT_IN_MS
        )
        AppLog.i("UsbAccessoryMode: ACC_REQ_START sent (len=$len), waiting for re-enumeration")
        runCatching { Thread.sleep(500) }
        return true
    }

    private fun sendString(conn: UsbDeviceConnection, index: Int, value: String): Boolean {
        val bytes = value.toByteArray()
        val len = conn.controlTransfer(
            UsbConstants.USB_TYPE_VENDOR,
            ACC_REQ_SEND_STRING,
            0,
            index,
            bytes,
            bytes.size,
            USB_TIMEOUT_IN_MS
        )
        if (len < 0) {
            AppLog.e("UsbAccessoryMode: SEND_STRING failed index=$index len=$len")
            return false
        }
        return true
    }

    companion object {
        private const val USB_TIMEOUT_IN_MS = 1000
        private const val MANUFACTURER = "Android"
        private const val MODEL = "Android Auto"
        private const val DESCRIPTION = "Android Auto"
        private const val VERSION = "2.0.1"
        private const val URI = "https://developer.android.com/auto/index.html"
        private const val SERIAL = "HU-AAAAAA001"

        private const val ACC_IDX_MAN = 0
        private const val ACC_IDX_MOD = 1
        private const val ACC_IDX_DES = 2
        private const val ACC_IDX_VER = 3
        private const val ACC_IDX_URI = 4
        private const val ACC_IDX_SER = 5

        private const val ACC_REQ_GET_PROTOCOL = 51
        private const val ACC_REQ_SEND_STRING = 52
        private const val ACC_REQ_START = 53
    }
}
