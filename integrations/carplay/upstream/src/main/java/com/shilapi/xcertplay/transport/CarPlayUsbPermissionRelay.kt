package com.shilapi.xcertplay.transport

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import java.util.concurrent.ConcurrentHashMap

/**
 * Explicit manifest-registered receiver target for `UsbManager.requestPermission` so
 * `PendingIntent.FLAG_MUTABLE` complies with Android 14+ (`targetSdk 35`) restrictions.
 */
class CarPlayUsbPermissionRelay : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        listeners[action]?.invoke(intent)
    }

    companion object {
        private val listeners = ConcurrentHashMap<String, (Intent) -> Unit>()

        fun register(action: String, listener: (Intent) -> Unit) {
            listeners[action] = listener
        }

        fun unregister(action: String, listener: (Intent) -> Unit) {
            listeners.remove(action, listener)
        }
    }
}
