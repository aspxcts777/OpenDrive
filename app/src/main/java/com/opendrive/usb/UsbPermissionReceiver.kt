package com.opendrive.usb

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager as AndroidUsbManager
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat

/**
 * Permission-aware BroadcastReceiver for USB attach, detach, and runtime permission grants.
 * Supports both explicit manifest-targeted PendingIntent broadcasts and dynamic attach/detach hooks.
 */
class UsbPermissionReceiver(
    private val onAttached: ((UsbDevice) -> Unit)? = null,
    private val onDetached: ((UsbDevice) -> Unit)? = null,
    private val onPermissionResult: ((UsbDevice, Boolean) -> Unit)? = null
) : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val device = IntentCompat.getParcelableExtra(
            intent,
            AndroidUsbManager.EXTRA_DEVICE,
            UsbDevice::class.java
        ) ?: return

        when (intent.action) {
            ACTION_USB_PERMISSION -> {
                val granted = intent.getBooleanExtra(
                    AndroidUsbManager.EXTRA_PERMISSION_GRANTED,
                    false
                )
                (onPermissionResult ?: activePermissionCallback)?.invoke(device, granted)
            }
            AndroidUsbManager.ACTION_USB_DEVICE_ATTACHED -> onAttached?.invoke(device)
            AndroidUsbManager.ACTION_USB_DEVICE_DETACHED -> onDetached?.invoke(device)
        }
    }

    fun register(context: Context) {
        activePermissionCallback = onPermissionResult
        val filter = IntentFilter().apply {
            addAction(ACTION_USB_PERMISSION)
            addAction(AndroidUsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(AndroidUsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        ContextCompat.registerReceiver(
            context,
            this,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    fun unregister(context: Context) {
        if (activePermissionCallback === onPermissionResult) {
            activePermissionCallback = null
        }
        runCatching { context.unregisterReceiver(this) }
    }

    companion object {
        const val ACTION_USB_PERMISSION = "com.opendrive.USB_PERMISSION"
        @Volatile
        private var activePermissionCallback: ((UsbDevice, Boolean) -> Unit)? = null
    }
}
