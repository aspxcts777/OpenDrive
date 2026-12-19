package com.andrerinas.openheadunit.connection.usb

import android.content.Context
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import com.andrerinas.openheadunit.utils.Utils
import java.util.Locale

class UsbDeviceCompat(val wrappedDevice: UsbDevice) {
    val deviceName: String get() = wrappedDevice.deviceName
    val vendorId: Int get() = wrappedDevice.vendorId
    val productId: Int get() = wrappedDevice.productId
    val uniqueName: String get() = getUniqueName(wrappedDevice)
    val isInAccessoryMode: Boolean get() = isInAccessoryMode(wrappedDevice)

    override fun toString(): String = String.format(Locale.US, "%s - %s", uniqueName, wrappedDevice.toString())

    companion object {
        private const val GOOGLE_VENDOR_ID = 0x18D1
        private val ACCESSORY_PRODUCT_IDS = setOf(0x2D00, 0x2D01, 0x2D02, 0x2D03, 0x2D04, 0x2D05)
        private val AAWIRELESS_IDLE_PIDS = setOf(0x4EE1, 0x4EE2)

        fun usbManager(context: Context): UsbManager? =
            context.getSystemService(Context.USB_SERVICE) as? UsbManager

        fun getUniqueName(device: UsbDevice): String {
            val vidHex = Utils.hex_get(device.vendorId.toShort())
            val pidHex = Utils.hex_get(device.productId.toShort())
            val vidPid = "VID: $vidHex PID: $pidHex"
            val manufacturer = device.manufacturerName?.takeIf { it.isNotBlank() }
            val product = device.productName?.takeIf { it.isNotBlank() }
            return if (manufacturer != null || product != null) {
                "${listOfNotNull(manufacturer, product).joinToString(" ")} ($vidPid)"
            } else {
                vidPid
            }
        }

        fun selectEndpoints(iface: UsbInterface): Pair<UsbEndpoint?, UsbEndpoint?> {
            val endpoints = (0 until iface.endpointCount).map { iface.getEndpoint(it) }
            val selection = UsbEndpointSelectionPolicy.select(
                endpoints.map {
                    UsbEndpointSelectionPolicy.Endpoint(
                        isInbound = it.direction == UsbConstants.USB_DIR_IN,
                        isBulk = it.type == UsbConstants.USB_ENDPOINT_XFER_BULK
                    )
                }
            )
            return Pair(
                selection.inIndex?.let { endpoints[it] },
                selection.outIndex?.let { endpoints[it] }
            )
        }

        fun isInAccessoryMode(device: UsbDevice): Boolean =
            device.vendorId == GOOGLE_VENDOR_ID && device.productId in ACCESSORY_PRODUCT_IDS

        fun isAawirelessIdle(device: UsbDevice): Boolean =
            device.vendorId == GOOGLE_VENDOR_ID && device.productId in AAWIRELESS_IDLE_PIDS

        private val NON_PHONE_VENDOR_IDS = setOf(
            0x05AC, // Apple
            0x1A86, // CH341 / QinHeng MFi bridge
            0x0403, // FTDI
            0x10C4, // Silicon Labs CP210x
            0x067B  // Prolific
        )
        private val KNOWN_ANDROID_VENDOR_IDS = setOf(
            0x18D1, // Google
            0x04E8, // Samsung
            0x2717, // Xiaomi
            0x2A70, // OnePlus
            0x12D1, // Huawei
            0x22D9, // Oppo / Realme
            0x2D95, // Vivo
            0x22B8, // Motorola
            0x1004, // LG
            0x054C, // Sony
            0x0B05, // Asus
            0x17EF, // Lenovo
            0x0E8D  // MediaTek
        )

        fun isAndroidDevice(device: UsbDevice): Boolean {
            if (isInAccessoryMode(device) || isAawirelessIdle(device)) return true
            if (device.vendorId in NON_PHONE_VENDOR_IDS) return false
            if (device.vendorId in KNOWN_ANDROID_VENDOR_IDS) return true
            for (i in 0 until device.interfaceCount) {
                val iface = device.getInterface(i)
                val isAdb = iface.interfaceClass == UsbConstants.USB_CLASS_VENDOR_SPEC &&
                    iface.interfaceSubclass == 0x42 &&
                    iface.interfaceProtocol == 0x01
                val isMtpOrPtp = iface.interfaceClass == UsbConstants.USB_CLASS_STILL_IMAGE &&
                    iface.interfaceSubclass == 0x01
                if (isAdb || isMtpOrPtp) return true
            }
            return device.manufacturerName?.contains("android", ignoreCase = true) == true ||
                device.productName?.contains("android", ignoreCase = true) == true
        }
    }
}
