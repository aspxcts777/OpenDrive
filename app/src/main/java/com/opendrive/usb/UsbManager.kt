package com.opendrive.usb

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager as AndroidUsbManager
import android.os.Build
import android.os.SystemClock
import com.andrerinas.openheadunit.connection.usb.UsbDeviceCompat
import com.andrerinas.openheadunit.connection.usb.UsbPermissionThrottle
import com.opendrive.nativebridge.NativeEngine
import java.util.concurrent.ConcurrentHashMap

enum class DetectedUsbRole {
    APPLE_IPHONE,
    ANDROID_PHONE,
    MFI_CH341_BRIDGE,
    UNKNOWN
}

data class DetectedUsbDevice(
    val device: UsbDevice,
    val role: DetectedUsbRole,
    val displayName: String,
    val hasPermission: Boolean,
    val vendorId: Int,
    val productId: Int
)

/**
 * Android-side USB enumeration, Rust core classification, and permission handling.
 * Never passes an unpermitted USB device handle to native or protocol code.
 */
class UsbManager(context: Context) {
    private val appContext = context.applicationContext
    private val systemUsb = appContext.getSystemService(Context.USB_SERVICE) as? AndroidUsbManager
    private val pendingPermissionRequests = ConcurrentHashMap<Int, Long>()

    fun listDevices(): List<DetectedUsbDevice> {
        val mgr = systemUsb ?: return emptyList()
        return mgr.deviceList.values.map { device ->
            val role = classifyDevice(device)
            val label = listOfNotNull(
                device.manufacturerName?.takeIf { it.isNotBlank() },
                device.productName?.takeIf { it.isNotBlank() }
            ).joinToString(" ").ifBlank {
                "USB %04X:%04X".format(device.vendorId, device.productId)
            }
            DetectedUsbDevice(
                device = device,
                role = role,
                displayName = label,
                hasPermission = mgr.hasPermission(device),
                vendorId = device.vendorId,
                productId = device.productId
            )
        }
    }

    fun classifyDevice(device: UsbDevice): DetectedUsbRole {
        if (device.vendorId == CH341_VENDOR_ID && device.productId == CH341_PRODUCT_ID) {
            return DetectedUsbRole.MFI_CH341_BRIDGE
        }
        if (NativeEngine.isLoaded) {
            val code = NativeEngine.classifyUsbDevice(
                device.vendorId,
                device.productId,
                device.manufacturerName,
                device.productName
            )
            when (code) {
                NativeEngine.DEVICE_IOS -> return DetectedUsbRole.APPLE_IPHONE
                NativeEngine.DEVICE_ANDROID -> return DetectedUsbRole.ANDROID_PHONE
            }
        }
        return fallbackClassify(device)
    }

    fun hasPermission(device: UsbDevice): Boolean =
        systemUsb?.hasPermission(device) == true

    fun requestPermission(device: UsbDevice): Boolean {
        val mgr = systemUsb ?: return false
        if (mgr.hasPermission(device)) return false
        if (!UsbPermissionThrottle.tryAcquirePrompt(device.deviceId)) {
            return false
        }
        pendingPermissionRequests[device.deviceId] = SystemClock.elapsedRealtime()
        val intent = Intent(appContext, UsbPermissionReceiver::class.java).apply {
            action = UsbPermissionReceiver.ACTION_USB_PERMISSION
        }
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val pendingIntent = PendingIntent.getBroadcast(appContext, device.deviceId, intent, flags)
        mgr.requestPermission(device, pendingIntent)
        return true
    }

    fun clearPermissionCooldown(deviceId: Int) {
        pendingPermissionRequests.remove(deviceId)
        UsbPermissionThrottle.clear(deviceId)
    }

    private fun fallbackClassify(device: UsbDevice): DetectedUsbRole {
        if (device.vendorId == APPLE_VENDOR_ID) {
            return DetectedUsbRole.APPLE_IPHONE
        }
        if (UsbDeviceCompat.isInAccessoryMode(device) || UsbDeviceCompat.isAndroidDevice(device)) {
            return DetectedUsbRole.ANDROID_PHONE
        }
        if (device.vendorId == GOOGLE_VENDOR_ID &&
            (device.productId in 0x2D00..0x2D05 || device.productId in 0x4EE0..0x4EE7)
        ) {
            return DetectedUsbRole.ANDROID_PHONE
        }
        for (i in 0 until device.interfaceCount) {
            val cls = device.getInterface(i).interfaceClass
            if (cls == UsbConstants.USB_CLASS_STILL_IMAGE || cls == UsbConstants.USB_CLASS_VENDOR_SPEC) {
                val mfg = device.manufacturerName.orEmpty()
                val prod = device.productName.orEmpty()
                if (mfg.contains("android", ignoreCase = true) ||
                    prod.contains("android", ignoreCase = true) ||
                    prod.contains("pixel", ignoreCase = true) ||
                    prod.contains("galaxy", ignoreCase = true)
                ) {
                    return DetectedUsbRole.ANDROID_PHONE
                }
            }
        }
        return DetectedUsbRole.UNKNOWN
    }

    companion object {
        const val APPLE_VENDOR_ID = 0x05AC
        const val GOOGLE_VENDOR_ID = 0x18D1
        const val CH341_VENDOR_ID = 0x1A86
        const val CH341_PRODUCT_ID = 0x5512
        private const val PERMISSION_REQUEST_COOLDOWN_MS = 15_000L
    }
}
